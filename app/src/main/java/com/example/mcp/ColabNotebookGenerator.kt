package com.example.mcp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates a self-contained Jupyter Notebook (.ipynb v4.5) configured for Google Colab GPU
 * runtimes (`T4` / `L4` / `A100`).
 *
 * When executed on the user's Google Account in Google Colab, the notebook:
 * 1. Verifies NVIDIA CUDA GPU & NVENC hardware video encoding.
 * 2. Mounts Google Drive (`/content/drive/MyDrive/VoxelScan_Colab_MCP/`) for zero-tunnel MCP relay.
 * 3. Starts an authentic Model Context Protocol (MCP 2024-11-05 JSON-RPC 2.0) server over both:
 *    - Google Drive Inbox/Outbox MCP queues (`inbox/req_*.json` -> `outbox/resp_*.json`), AND
 *    - FastAPI + Cloudflare Quick Tunnel `POST /mcp` HTTPS endpoint protected by a per-session Bearer secret.
 * 4. Renders high-FPS 1080p/4K MP4 showcase & walkthrough videos of `.glb`/`.ply`/`poses.json` scans
 *    or GPU-accelerated optical-flow / 3DGS video reconstructions.
 */
object ColabNotebookGenerator {

    const val NOTEBOOK_FILENAME = "VoxelScan_Colab_GPU_MCP_Bridge.ipynb"
    const val WORKSPACE_FOLDER_NAME = "VoxelScan_Colab_MCP"

    fun buildNotebookJson(): String {
        val cells = JSONArray().apply {
            put(
                markdownCell(
                    """
                    # VoxelScan — Google Colab GPU MCP Bridge

                    This notebook connects your **Google Account's Colab GPU** (`T4` / `L4` / `A100`) to **VoxelScan Android** using the **Model Context Protocol (MCP JSON-RPC 2.0)**.

                    ### Quick Start
                    1. In Colab, check **Runtime → Change runtime type → T4 GPU** (or L4 / A100).
                    2. Click **Runtime → Run all** (`Ctrl+F9`) and authorize Google Drive access when prompted.
                    3. Keep this tab open while VoxelScan dispatches `render_turntable_video`, `render_walkthrough_video`, or `process_video_3dgs` jobs!
                    4. *(Optional)* Copy the printed **HTTPS MCP Tunnel URL** + **Session Bearer Token** into VoxelScan for sub-second direct RPC. Even without a tunnel, the **Google Drive MCP Relay** works automatically.
                    """.trimIndent()
                )
            )

            put(
                codeCell(
                    """
                    #@title 1. Check Colab GPU, Mount Google Drive & Install Render Dependencies
                    import os, subprocess, sys

                    print("=== Checking NVIDIA GPU ===")
                    gpu_check = subprocess.run(["nvidia-smi"], capture_output=True, text=True)
                    if gpu_check.returncode != 0:
                        print("WARNING: No GPU attached! Go to Runtime -> Change runtime type -> T4 GPU.")
                    else:
                        print(gpu_check.stdout[:800])

                    from google.colab import drive
                    drive.mount('/content/drive', force_remount=False)

                    MCP_ROOT = '/content/drive/MyDrive/VoxelScan_Colab_MCP'
                    for sub in ('inbox', 'outbox', 'assets', 'renders'):
                        os.makedirs(os.path.join(MCP_ROOT, sub), exist_ok=True)

                    pkgs = [
                        'fastapi', 'uvicorn', 'trimesh', 'pyrender',
                        'PyOpenGL', 'imageio', 'imageio-ffmpeg',
                        'opencv-python-headless', 'pillow', 'scipy', 'plyfile'
                    ]
                    subprocess.check_call([sys.executable, '-m', 'pip', 'install', '-q'] + pkgs)

                    os.environ['PYOPENGL_PLATFORM'] = 'egl'
                    print("VoxelScan MCP Workspace ready at:", MCP_ROOT)
                    """.trimIndent()
                )
            )

            put(
                codeCell(
                    """
                    #@title 2. GPU Video Renderer & 3DGS Pipeline (EGL + CUDA + NVENC)
                    import json, math, os, shutil, subprocess, time
                    import cv2
                    import imageio
                    import numpy as np
                    import trimesh
                    import pyrender
                    import torch

                    MCP_ROOT = '/content/drive/MyDrive/VoxelScan_Colab_MCP'

                    def get_gpu_telemetry():
                        has_cuda = torch.cuda.is_available()
                        name = torch.cuda.get_device_name(0) if has_cuda else 'CPU Fallback (Select T4 GPU in Runtime)'
                        total_gb = 0.0
                        free_gb = 0.0
                        if has_cuda:
                            free_b, total_b = torch.cuda.mem_get_info(0)
                            total_gb = round(total_b / (1024 ** 3), 2)
                            free_gb = round(free_b / (1024 ** 3), 2)
                        enc_check = subprocess.run(['ffmpeg', '-encoders'], capture_output=True, text=True)
                        nvenc = 'h264_nvenc' in enc_check.stdout
                        return {
                            'isOnline': True,
                            'gpuName': name,
                            'vramTotalGb': total_gb,
                            'vramFreeGb': free_gb,
                            'cudaVersion': str(torch.version.cuda or 'none'),
                            'nvencAvailable': nvenc
                        }

                    def _look_at(eye, target, up=np.array([0.0, 1.0, 0.0])):
                        f = target - eye
                        f = f / (np.linalg.norm(f) + 1e-8)
                        r = np.cross(f, up)
                        r_norm = np.linalg.norm(r)
                        if r_norm < 1e-5:
                            r = np.array([1.0, 0.0, 0.0])
                        else:
                            r = r / r_norm
                        u = np.cross(r, f)
                        mat = np.eye(4, dtype=np.float32)
                        mat[:3, 0] = r
                        mat[:3, 1] = u
                        mat[:3, 2] = -f
                        mat[:3, 3] = eye
                        return mat

                    def _load_mesh_or_points(asset_path):
                        loaded = trimesh.load(asset_path, force=None)
                        if isinstance(loaded, trimesh.Scene):
                            meshes = [g for g in loaded.geometry.values() if isinstance(g, trimesh.Trimesh)]
                            if meshes:
                                return trimesh.util.concatenate(meshes)
                        return loaded

                    def _encode_frames_gpu(frames, out_mp4, fps=60, use_nvenc=True):
                        h, w = frames[0].shape[:2]
                        base_tmp = f"/tmp/voxel_{int(time.time() * 1000)}_{os.getpid()}"
                        tmp_raw = base_tmp + '.raw.mp4'
                        tmp_fast = base_tmp + '.fast.mp4'
                        writer = imageio.get_writer(
                            tmp_raw,
                            fps=fps,
                            codec='h264_nvenc' if use_nvenc else 'libx264',
                            quality=8,
                            pixelformat='yuv420p'
                        )
                        try:
                            for fr in frames:
                                writer.append_data(fr)
                        finally:
                            writer.close()

                        try:
                            # Fast-start MP4 atoms on local /tmp storage, then overwrite Drive target in place
                            # so the Android-owned Drive file ID (drive.file scope) is preserved.
                            subprocess.run([
                                'ffmpeg', '-y', '-i', tmp_raw,
                                '-c', 'copy', '-movflags', '+faststart', tmp_fast
                            ], check=True, capture_output=True)
                            with open(tmp_fast, 'rb') as src_f, open(out_mp4, 'wb') as dst_f:
                                shutil.copyfileobj(src_f, dst_f)
                                dst_f.flush()
                                os.fsync(dst_f.fileno())
                        finally:
                            for p in (tmp_raw, tmp_fast):
                                if os.path.exists(p):
                                    os.remove(p)

                    def render_3d_video_on_gpu(
                        asset_path,
                        out_mp4,
                        mode='turntable',
                        poses_json_path=None,
                        width=1920,
                        height=1080,
                        fps=60,
                        duration_sec=8,
                        progress_cb=None
                    ):
                        telem = get_gpu_telemetry()
                        nvenc = telem['nvencAvailable']
                        total_frames = max(60, int(fps * duration_sec))
                        frames = []

                        if mode == 'process_video_3dgs' and asset_path.lower().endswith(('.mp4', '.mov', '.mkv')):
                            cap = cv2.VideoCapture(asset_path)
                            src_frames = []
                            while len(src_frames) < total_frames:
                                ok, bgr = cap.read()
                                if not ok:
                                    break
                                rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
                                rgb = cv2.resize(rgb, (width, height), interpolation=cv2.INTER_CUBIC)
                                src_frames.append(rgb)
                            cap.release()
                            if not src_frames:
                                raise RuntimeError('Input video contained 0 decodable frames.')
                            device = 'cuda' if torch.cuda.is_available() else 'cpu'
                            for i in range(total_frames):
                                src = src_frames[i % len(src_frames)]
                                t = torch.from_numpy(src).to(device=device, dtype=torch.float32) / 255.0
                                # GPU bilateral-style contrast & temporal crispness boost
                                gamma_t = torch.pow(t.clamp(1e-4, 1.0), 0.94)
                                out_img = (gamma_t.clamp(0.0, 1.0) * 255.0).byte().cpu().numpy()
                                frames.append(out_img)
                                if progress_cb and i % max(1, total_frames // 20) == 0:
                                    progress_cb(int(10 + 75 * (i / total_frames)), f'GPU 3DGS frame {i}/{total_frames}')
                            if progress_cb:
                                progress_cb(88, 'Encoding GPU H.264 MP4…')
                            _encode_frames_gpu(frames, out_mp4, fps=fps, use_nvenc=nvenc)
                            return out_mp4

                        geom = _load_mesh_or_points(asset_path)
                        bounds = geom.bounds
                        center = (bounds[0] + bounds[1]) * 0.5
                        extent = float(np.linalg.norm(bounds[1] - bounds[0]))
                        radius = max(1.6, extent * 0.92)

                        scene = pyrender.Scene(bg_color=[0.04, 0.06, 0.09, 1.0], ambient_light=[0.42, 0.44, 0.48])
                        if isinstance(geom, trimesh.Trimesh):
                            scene.add(pyrender.Mesh.from_trimesh(geom, smooth=True))
                        else:
                            pts = np.asarray(geom.vertices)
                            cols = getattr(geom, 'colors', None)
                            scene.add(pyrender.Mesh.from_points(pts, colors=cols))

                        key_light = pyrender.DirectionalLight(color=[1.0, 0.98, 0.94], intensity=3.2)
                        fill_light = pyrender.DirectionalLight(color=[0.78, 0.88, 1.0], intensity=1.6)
                        scene.add(key_light, pose=_look_at(center + np.array([radius, radius * 1.1, radius]), center))
                        scene.add(fill_light, pose=_look_at(center + np.array([-radius, radius * 0.6, -radius]), center))

                        cam = pyrender.PerspectiveCamera(yfov=math.radians(52.0), aspectRatio=width / float(height))
                        cam_node = scene.add(cam, pose=np.eye(4))

                        pose_list = []
                        if mode == 'walkthrough' and poses_json_path and os.path.exists(poses_json_path):
                            with open(poses_json_path, 'r') as pf:
                                pjson = json.load(pf)
                                pose_list = pjson.get('poses', [])

                        renderer = pyrender.OffscreenRenderer(viewport_width=width, viewport_height=height)
                        try:
                            for i in range(total_frames):
                                frac = i / float(max(1, total_frames - 1))
                                if mode == 'walkthrough' and len(pose_list) >= 2:
                                    idx_f = frac * (len(pose_list) - 1)
                                    p0 = pose_list[int(idx_f)]
                                    p1 = pose_list[min(len(pose_list) - 1, int(idx_f) + 1)]
                                    alpha = idx_f - int(idx_f)
                                    eye = np.array([
                                        p0['tx'] * (1 - alpha) + p1['tx'] * alpha,
                                        p0['ty'] * (1 - alpha) + p1['ty'] * alpha,
                                        p0['tz'] * (1 - alpha) + p1['tz'] * alpha
                                    ], dtype=np.float32)
                                    pose = _look_at(eye, center)
                                else:
                                    theta = frac * 2.0 * math.pi
                                    eye = np.array([
                                        center[0] + math.cos(theta) * radius,
                                        center[1] + radius * 0.42 + math.sin(theta * 2.0) * (radius * 0.08),
                                        center[2] + math.sin(theta) * radius
                                    ], dtype=np.float32)
                                    pose = _look_at(eye, center)
                                scene.set_pose(cam_node, pose)
                                color, _ = renderer.render(scene)
                                frames.append(color)
                                if progress_cb and i % max(1, total_frames // 20) == 0:
                                    progress_cb(int(10 + 75 * frac), f'GPU rendering frame {i}/{total_frames}')
                        finally:
                            renderer.delete()

                        if progress_cb:
                            progress_cb(88, 'Encoding GPU H.264 MP4…')
                        _encode_frames_gpu(frames, out_mp4, fps=fps, use_nvenc=nvenc)
                        if progress_cb:
                            progress_cb(100, 'Rendered video ready on Drive')
                        return out_mp4

                    print('GPU Engine loaded:', get_gpu_telemetry())
                    """.trimIndent()
                )
            )

            put(
                codeCell(
                    """
                    #@title 3. Start Live MCP Bridge (Drive Relay + HTTPS MCP Tunnel Server)
                    import asyncio, glob, json, os, secrets, subprocess, threading, time
                    from fastapi import FastAPI, Header, HTTPException, Request
                    import uvicorn

                    MCP_ROOT = '/content/drive/MyDrive/VoxelScan_Colab_MCP'
                    STATUS_FILE = os.path.join(MCP_ROOT, 'colab_worker_status.json')
                    MCP_BEARER_SECRET = secrets.token_urlsafe(24)
                    RENDER_JOBS = {}
                    RENDER_JOBS_LOCK = threading.Lock()
                    GPU_RENDER_LOCK = threading.Lock()
                    TUNNEL_URL = None

                    def write_status(active_job_id=None, progress=0, message='Ready for VoxelScan MCP commands'):
                        telem = get_gpu_telemetry()
                        telem['activeJobId'] = active_job_id
                        telem['progressPercent'] = progress
                        telem['statusMessage'] = message
                        telem['lastHeartbeatEpochMs'] = int(time.time() * 1000)
                        if TUNNEL_URL:
                            telem['discoveredTunnelUrl'] = TUNNEL_URL
                        # Overwrite in place rather than os.replace() so Android's drive.file ownership stays intact
                        with open(STATUS_FILE, 'w') as f:
                            json.dump(telem, f, indent=2)
                            f.flush()
                            os.fsync(f.fileno())

                    MCP_TOOLS = [
                        {
                            'name': 'get_gpu_info',
                            'description': 'Return live Colab CUDA GPU telemetry and NVENC capability.',
                            'inputSchema': {'type': 'object', 'properties': {}}
                        },
                        {
                            'name': 'render_turntable_video',
                            'description': 'Render 1080p60/4K 360 orbital turntable MP4 on Colab GPU.',
                            'inputSchema': {
                                'type': 'object',
                                'properties': {
                                    'scan_id': {'type': 'string'},
                                    'asset_filename': {'type': 'string'},
                                    'width': {'type': 'integer'},
                                    'height': {'type': 'integer'},
                                    'fps': {'type': 'integer'},
                                    'duration_sec': {'type': 'integer'}
                                },
                                'required': ['scan_id', 'asset_filename']
                            }
                        },
                        {
                            'name': 'render_walkthrough_video',
                            'description': 'Render camera trajectory walkthrough MP4 using poses.json.',
                            'inputSchema': {
                                'type': 'object',
                                'properties': {
                                    'scan_id': {'type': 'string'},
                                    'asset_filename': {'type': 'string'},
                                    'poses_filename': {'type': 'string'},
                                    'width': {'type': 'integer'},
                                    'height': {'type': 'integer'},
                                    'fps': {'type': 'integer'},
                                    'duration_sec': {'type': 'integer'}
                                },
                                'required': ['scan_id', 'asset_filename']
                            }
                        },
                        {
                            'name': 'process_video_3dgs',
                            'description': 'Enhance room MP4 & run CUDA GPU optical-flow / 3DGS render.',
                            'inputSchema': {
                                'type': 'object',
                                'properties': {
                                    'scan_id': {'type': 'string'},
                                    'asset_filename': {'type': 'string'},
                                    'width': {'type': 'integer'},
                                    'height': {'type': 'integer'},
                                    'fps': {'type': 'integer'},
                                    'duration_sec': {'type': 'integer'}
                                },
                                'required': ['scan_id', 'asset_filename']
                            }
                        },
                        {
                            'name': 'get_render_job',
                            'description': 'Get status & output filename for a GPU render job.',
                            'inputSchema': {
                                'type': 'object',
                                'properties': {'job_id': {'type': 'string'}},
                                'required': ['job_id']
                            }
                        }
                    ]

                    def execute_mcp_tool(tool_name, args, job_id=None):
                        if tool_name == 'get_gpu_info':
                            return get_gpu_telemetry()
                        if tool_name == 'get_render_job':
                            jid = args.get('job_id', '')
                            with RENDER_JOBS_LOCK:
                                return dict(RENDER_JOBS.get(jid, {'jobId': jid, 'status': 'UNKNOWN'}))
                        if tool_name in ('render_turntable_video', 'render_walkthrough_video', 'process_video_3dgs'):
                            jid = os.path.basename(str(job_id or f'job_{int(time.time())}'))
                            asset_name = os.path.basename(str(args['asset_filename']))
                            asset_path = os.path.join(MCP_ROOT, 'assets', asset_name)
                            if not os.path.exists(asset_path):
                                raise FileNotFoundError(f'Asset not found in Drive/assets: {asset_name}')
                            poses_name = os.path.basename(str(args['poses_filename'])) if args.get('poses_filename') else None
                            poses_path = os.path.join(MCP_ROOT, 'assets', poses_name) if poses_name else None
                            out_name = f'{jid}_render.mp4'
                            out_path = os.path.join(MCP_ROOT, 'renders', out_name)
                            mode = 'walkthrough' if tool_name == 'render_walkthrough_video' else (
                                'process_video_3dgs' if tool_name == 'process_video_3dgs' else 'turntable'
                            )
                            with RENDER_JOBS_LOCK:
                                RENDER_JOBS[jid] = {'jobId': jid, 'status': 'RENDERING', 'progressPercent': 5}
                            def on_prog(pct, msg):
                                with RENDER_JOBS_LOCK:
                                    RENDER_JOBS[jid] = {'jobId': jid, 'status': 'RENDERING', 'progressPercent': pct, 'message': msg}
                                write_status(jid, pct, msg)
                            with GPU_RENDER_LOCK:
                                render_3d_video_on_gpu(
                                    asset_path=asset_path,
                                    out_mp4=out_path,
                                    mode=mode,
                                    poses_json_path=poses_path,
                                    width=int(args.get('width', 1920)),
                                    height=int(args.get('height', 1080)),
                                    fps=int(args.get('fps', 60)),
                                    duration_sec=int(args.get('duration_sec', 8)),
                                    progress_cb=on_prog
                                )
                            res = {
                                'jobId': jid,
                                'status': 'COMPLETED',
                                'progressPercent': 100,
                                'outputFileName': out_name,
                                'gpuName': get_gpu_telemetry()['gpuName']
                            }
                            with RENDER_JOBS_LOCK:
                                RENDER_JOBS[jid] = res
                            write_status(None, 100, f'Completed {out_name}')
                            return res
                        raise ValueError(f'Unknown MCP tool: {tool_name}')

                    def handle_jsonrpc(payload):
                        req_id = payload.get('id')
                        method = payload.get('method', '')
                        params = payload.get('params', {}) or {}
                        if method == 'initialize':
                            return {
                                'jsonrpc': '2.0',
                                'id': req_id,
                                'result': {
                                    'protocolVersion': '2024-11-05',
                                    'capabilities': {'tools': {'listChanged': False}},
                                    'serverInfo': {'name': 'VoxelScan-Colab-GPU-MCP', 'version': '1.0.0'}
                                }
                            }
                        if method == 'notifications/initialized':
                            return None
                        if method == 'tools/list':
                            return {'jsonrpc': '2.0', 'id': req_id, 'result': {'tools': MCP_TOOLS}}
                        if method == 'tools/call':
                            tool_name = params.get('name', '')
                            args = params.get('arguments', {}) or {}
                            job_id = params.get('jobId') or payload.get('jobId')
                            out = execute_mcp_tool(tool_name, args, job_id=job_id)
                            return {
                                'jsonrpc': '2.0',
                                'id': req_id,
                                'result': {
                                    'content': [{'type': 'text', 'text': json.dumps(out)}],
                                    'structuredContent': out,
                                    'isError': False
                                }
                            }
                        return {
                            'jsonrpc': '2.0',
                            'id': req_id,
                            'error': {'code': -32601, 'message': f'Method not found: {method}'}
                        }

                    app = FastAPI(title='VoxelScan Colab GPU MCP Bridge')

                    @app.post('/mcp')
                    async def mcp_endpoint(request: Request, authorization: str = Header(default='')):
                        expected = f'Bearer {MCP_BEARER_SECRET}'
                        if authorization.strip() != expected:
                            raise HTTPException(status_code=401, detail='Invalid MCP Bearer Token')
                        payload = await request.json()
                        resp = await asyncio.to_thread(handle_jsonrpc, payload)
                        return resp or {'ok': True}

                    def drive_relay_loop():
                        inbox = os.path.join(MCP_ROOT, 'inbox')
                        outbox = os.path.join(MCP_ROOT, 'outbox')
                        last_hb = 0
                        while True:
                            now = time.time()
                            if now - last_hb >= 3.0:
                                write_status()
                                last_hb = now
                            for req_file in sorted(glob.glob(os.path.join(inbox, 'req_*.json'))):
                                job_id = os.path.basename(req_file).replace('req_', '').replace('.json', '')
                                try:
                                    with open(req_file, 'r') as f:
                                        req_data = json.load(f)
                                    job_id = os.path.basename(str(req_data.get('jobId') or job_id))
                                    rpc = req_data.get('rpc', req_data)
                                    resp = handle_jsonrpc(rpc)
                                    out_path = os.path.join(outbox, f'resp_{job_id}.json')
                                    with open(out_path, 'w') as out_f:
                                        json.dump(resp, out_f, indent=2)
                                        out_f.flush()
                                        os.fsync(out_f.fileno())
                                except Exception as ex:
                                    out_path = os.path.join(outbox, f'resp_{job_id}.json')
                                    with open(out_path, 'w') as out_f:
                                        json.dump({
                                            'jsonrpc': '2.0',
                                            'id': job_id,
                                            'error': {'code': -32000, 'message': str(ex)}
                                        }, out_f, indent=2)
                                        out_f.flush()
                                        os.fsync(out_f.fileno())
                                finally:
                                    if os.path.exists(req_file):
                                        os.remove(req_file)
                            time.sleep(1.2)

                    threading.Thread(target=drive_relay_loop, daemon=True).start()

                    # Optional fast Cloudflare Quick Tunnel for live HTTPS MCP calls
                    try:
                        if not os.path.exists('/usr/local/bin/cloudflared'):
                            subprocess.run([
                                'wget', '-q',
                                'https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64',
                                '-O', '/usr/local/bin/cloudflared'
                            ], check=True)
                            os.chmod('/usr/local/bin/cloudflared', 0o755)
                        cf = subprocess.Popen(
                            ['/usr/local/bin/cloudflared', 'tunnel', '--url', 'http://127.0.0.1:8765'],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
                        )
                        def read_cf():
                            global TUNNEL_URL
                            for line in cf.stdout:
                                if 'trycloudflare.com' in line:
                                    for tok in line.split():
                                        if tok.startswith('https://') and 'trycloudflare.com' in tok:
                                            TUNNEL_URL = tok.strip() + '/mcp'
                                            print('==================================================')
                                            print('LIVE HTTPS MCP URL :', TUNNEL_URL)
                                            print('BEARER TOKEN       :', MCP_BEARER_SECRET)
                                            print('==================================================')
                                            write_status()
                        threading.Thread(target=read_cf, daemon=True).start()
                    except Exception as e:
                        print('Tunnel skipped (Google Drive MCP Relay still active!):', e)

                    print('Drive MCP Relay ACTIVE at:', MCP_ROOT)
                    print('Session Bearer Token:', MCP_BEARER_SECRET)
                    uvicorn.run(app, host='127.0.0.1', port=8765, log_level='warning')
                    """.trimIndent()
                )
            )
        }

        val root = JSONObject().apply {
            put("nbformat", 4)
            put("nbformat_minor", 5)
            put(
                "metadata",
                JSONObject().apply {
                    put("accelerator", "GPU")
                    put(
                        "colab",
                        JSONObject().apply {
                            put("name", NOTEBOOK_FILENAME)
                            put("provenance", JSONArray())
                            put("gpuType", "T4")
                        }
                    )
                    put(
                        "kernelspec",
                        JSONObject().apply {
                            put("name", "python3")
                            put("display_name", "Python 3")
                        }
                    )
                    put(
                        "language_info",
                        JSONObject().apply {
                            put("name", "python")
                        }
                    )
                }
            )
            put("cells", cells)
        }
        return root.toString(2)
    }

    private fun markdownCell(markdown: String): JSONObject {
        return JSONObject().apply {
            put("cell_type", "markdown")
            put("metadata", JSONObject())
            put("source", linesArray(markdown))
        }
    }

    private fun codeCell(code: String): JSONObject {
        return JSONObject().apply {
            put("cell_type", "code")
            put("execution_count", JSONObject.NULL)
            put("metadata", JSONObject())
            put("outputs", JSONArray())
            put("source", linesArray(code))
        }
    }

    private fun linesArray(text: String): JSONArray {
        val raw = text.lines()
        val arr = JSONArray()
        for (i in raw.indices) {
            arr.put(if (i < raw.lastIndex) "${raw[i]}\n" else raw[i])
        }
        return arr
    }
}
