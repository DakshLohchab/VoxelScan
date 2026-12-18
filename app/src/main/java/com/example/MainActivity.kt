package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.auth.GoogleAuthHelper
import com.example.data.ScanRepository
import com.example.firebase.configureAppCheck
import com.example.mcp.ColabMcpBridgeManager
import com.example.ui.arviewer.ArViewerScreen
import com.example.ui.arviewer.ArViewerViewModel
import com.example.ui.auth.AuthScreen
import com.example.ui.library.ScanLibraryScreen
import com.example.ui.library.ScanLibraryViewModel
import com.example.ui.scanner.ScannerScreen
import com.example.ui.scanner.SpatialScannerViewModel
import com.example.ui.theme.VoxelScanTheme
import com.example.ui.viewer.Viewer3DScreen
import com.example.ui.viewer.Viewer3DViewModel
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth

private const val ROUTE_LIBRARY = "scan_library"
private const val ROUTE_SCANNER = "spatial_scanner/{arSupported}"
private const val ROUTE_VIEWER = "viewer_3d/{scanId}"
private const val ROUTE_AR_VIEWER = "ar_viewer/{scanId}/{arSupported}"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val firebaseReady = FirebaseApp.initializeApp(this) != null
        if (firebaseReady) configureAppCheck(this, intent)

        enableEdgeToEdge()

        setContent {
            VoxelScanTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (firebaseReady) {
                        VoxelScanRoot()
                    } else {
                        Box(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(stringResource(R.string.firebase_setup_required))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoxelScanRoot() {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose { Firebase.auth.removeAuthStateListener(listener) }
    }

    if (currentUser == null) {
        AuthScreen(
            onAuthSuccess = { currentUser = Firebase.auth.currentUser }
        )
    } else {
        val uid = currentUser!!.uid
        val email = currentUser!!.email
        key(uid) {
            AuthenticatedVoxelScanNavHost(
                userId = uid,
                userEmail = email
            )
        }
    }
}

@Composable
private fun AuthenticatedVoxelScanNavHost(
    userId: String,
    userEmail: String?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val navController = rememberNavController()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val scanRepository = remember(context) { ScanRepository(context) }
    val colabMcpManager = remember(userId, scanRepository) {
        ColabMcpBridgeManager(
            context = context,
            scansDir = scanRepository.getScansDirectory(),
            userEmail = userEmail
        )
    }
    DisposableEffect(colabMcpManager) {
        onDispose { colabMcpManager.close() }
    }

    NavHost(
        navController = navController,
        startDestination = ROUTE_LIBRARY
    ) {
        composable(ROUTE_LIBRARY) {
            val libraryViewModel: ScanLibraryViewModel = viewModel(
                key = "library_$userId",
                factory = viewModelFactory {
                    initializer {
                        ScanLibraryViewModel(
                            userId = userId,
                            scanRepository = scanRepository
                        )
                    }
                }
            )
            ScanLibraryScreen(
                viewModel = libraryViewModel,
                userEmail = userEmail,
                colabMcpManager = colabMcpManager,
                onStartNewScan = { arSupported ->
                    navController.navigate("spatial_scanner/$arSupported")
                },
                onOpenLiveAr = { arSupported ->
                    navController.navigate("ar_viewer/live/$arSupported")
                },
                onOpenViewer = { scanId ->
                    navController.navigate("viewer_3d/$scanId")
                },
                onSignOut = {
                    GoogleAuthHelper.signOut(
                        credentialManager = credentialManager,
                        scope = scope
                    )
                }
            )
        }

        composable(
            route = ROUTE_SCANNER,
            arguments = listOf(
                navArgument("arSupported") { type = NavType.BoolType }
            )
        ) { backStackEntry ->
            val arSupported = backStackEntry.arguments?.getBoolean("arSupported") ?: false
            val scannerViewModel: SpatialScannerViewModel = viewModel(
                key = "scanner_${backStackEntry.id}",
                factory = viewModelFactory {
                    initializer {
                        SpatialScannerViewModel(
                            userId = userId,
                            arCoreSupported = arSupported,
                            scanRepository = scanRepository
                        )
                    }
                }
            )
            ScannerScreen(
                viewModel = scannerViewModel,
                onBack = { navController.popBackStack() },
                onScanBuilt = { scanId ->
                    navController.navigate("viewer_3d/$scanId") {
                        popUpTo(ROUTE_LIBRARY) { inclusive = false }
                    }
                }
            )
        }

        composable(
            route = ROUTE_VIEWER,
            arguments = listOf(
                navArgument("scanId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val scanId = backStackEntry.arguments?.getString("scanId").orEmpty()
            val viewerViewModel: Viewer3DViewModel = viewModel(
                key = "viewer_${userId}_$scanId",
                factory = viewModelFactory {
                    initializer {
                        Viewer3DViewModel(
                            userId = userId,
                            scanId = scanId,
                            scanRepository = scanRepository
                        )
                    }
                }
            )
            Viewer3DScreen(
                viewModel = viewerViewModel,
                colabMcpManager = colabMcpManager,
                onBack = { navController.popBackStack() },
                onOpenArViewer = { targetScanId, arSupported ->
                    navController.navigate("ar_viewer/$targetScanId/$arSupported")
                }
            )
        }

        composable(
            route = ROUTE_AR_VIEWER,
            arguments = listOf(
                navArgument("scanId") { type = NavType.StringType },
                navArgument("arSupported") { type = NavType.BoolType }
            )
        ) { backStackEntry ->
            val targetScanId = backStackEntry.arguments?.getString("scanId")
            val arSupported = backStackEntry.arguments?.getBoolean("arSupported") ?: false
            val arViewerViewModel: ArViewerViewModel = viewModel(
                key = "ar_viewer_${backStackEntry.id}",
                factory = viewModelFactory {
                    initializer {
                        ArViewerViewModel(
                            userId = userId,
                            scanId = targetScanId,
                            arCoreSupported = arSupported,
                            scanRepository = scanRepository
                        )
                    }
                }
            )
            ArViewerScreen(
                viewModel = arViewerViewModel,
                onBack = { navController.popBackStack() }
            )
        }
    }
}
