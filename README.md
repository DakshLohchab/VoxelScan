# VoxelScan

VoxelScan is an Android app that reconstructs rooms from phone scans. It combines ARCore camera tracking and depth estimates into a 3D mesh, then projects real camera pixels onto surfaces where the recorded depth agrees with the mesh. The **Photo** viewer and textured **GLB** export preserve details such as furniture finishes, fabric patterns, and wall posters wherever the scan captures them clearly.

## Scan a room

1. Open VoxelScan on an ARCore-capable Android phone, grant camera access, and select **Start Scan**.
2. Walk slowly around the room. Capture overlapping views of the walls, floor, corners, and furniture. Good lighting and steady movement help the camera track the room.
3. Select **Finish & Build 3D**. Open the saved scan and use **Photo** mode when camera textures are available.
4. Choose **Export 3D → GLB** to open the textured mesh in Blender or another glTF viewer. OBJ and PLY exports carry geometry and vertex colors.

Camera textures depend on coverage, depth quality, and tracking. Surface edges can show seams or holes, especially around reflective objects, thin details, and areas hidden from the camera. The app currently captures through ARCore, and prerecorded MP4 import is outside the current workflow.

## Build and test

Use JDK 21 and the Android SDK Platform for API 36.1. Set `ANDROID_HOME` or let Android Studio configure the SDK path. The repository wrapper pins Gradle 9.3.1. The app supports Android 7.0 (API 24) and later, with ARCore support required for room scanning.

The debug build uses a local `debug.keystore` at the repository root. If the file is missing, generate one for local debug signing.

```sh
keytool -genkeypair -keystore debug.keystore -storetype JKS \
  -storepass android -keypass android -alias androiddebugkey \
  -dname 'CN=Android Debug,O=Android,C=US' -keyalg RSA -keysize 2048 -validity 10000
```

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. For sign-in and live scanning, add the Firebase project's `google-services.json` at `app/src/debug/google-services.json` or `app/google-services.json`. The Firebase configuration must match the Android application ID `com.aistudio.voxelscan.kxrmpq` and include a web OAuth client for Google Sign-In. Rebuild after adding the file. Keep local Firebase configuration and signing files out of Git.

## Reconstruction check

The VoxelScan pipeline replayed **89 RGB-D frames** from a recorded lounge using the dataset's depth maps and camera poses. It exported a textured GLB with **126,720 triangles** and a **2848 × 2848** texture atlas. The export passed Khronos glTF validation with zero errors and warnings, and Blender opened and rendered it. This check exercised the recorded-frame reconstruction and export pipeline. Live Android capture requires a separate test on a phone. [Open3D Lounge RGB-D dataset](https://www.open3d.org/docs/latest/python_api/open3d.data.LoungeRGBDImages.html)

RoomAR served as a reference for using measured room boundaries. VoxelScan's photo-texturing pipeline projects camera pixels onto the reconstructed geometry. [RoomAR](https://github.com/colbehr/RoomAR)

## License

VoxelScan is available under the [MIT License](LICENSE). Third-party assets and dependencies retain their respective licenses.
