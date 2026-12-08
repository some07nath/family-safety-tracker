package com.familysafety.tracker.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.familysafety.tracker.FamilySafetyApp
import com.familysafety.tracker.sync.BackgroundCheckInService
import com.familysafety.tracker.ui.screens.FamilyListScreen
import com.familysafety.tracker.ui.screens.SettingsScreen
import com.familysafety.tracker.ui.theme.FamilySafetyTheme
import com.familysafety.tracker.ui.theme.PrimaryBlue

class MainActivity : ComponentActivity() {

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        val notificationGranted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            permissions[Manifest.permission.POST_NOTIFICATIONS] == true
        val repository = FamilySafetyApp.instance.repository
        val (hasLocation, _) = repository.checkLocationReadiness()
        if (fineGranted || coarseGranted) {
            repository.refreshCurrentUserLocation()
            BackgroundCheckInService.startFromForeground(this)
        } else if (notificationGranted && hasLocation) {
            BackgroundCheckInService.startFromForeground(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestStartupLocationPermissions()

        val repository = FamilySafetyApp.instance.repository

        setContent {
            FamilySafetyTheme {
                var selectedTab by remember { mutableIntStateOf(0) }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    bottomBar = {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.People, contentDescription = "Family") },
                                label = { Text("Family") },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = PrimaryBlue)
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                label = { Text("Settings") },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = PrimaryBlue)
                            )
                        }
                    }
                ) { innerPadding ->
                    when (selectedTab) {
                        0 -> FamilyListScreen(
                            repository = repository,
                            onRequestLocationPermission = { launchLocationPermissionPrompt() },
                            modifier = Modifier.padding(innerPadding)
                        )
                        1 -> SettingsScreen(
                            repository = repository,
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        FamilySafetyApp.instance.repository.onAppForegrounded()
    }

    override fun onResume() {
        super.onResume()
        val repository = FamilySafetyApp.instance.repository
        repository.checkLocationReadiness()
        repository.refreshScheduleStatus()
    }

    override fun onStop() {
        super.onStop()
        FamilySafetyApp.instance.repository.onAppBackgrounded()
    }

    private fun requestStartupLocationPermissions() {
        val hasFine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val needsNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            launchLocationPermissionPrompt()
        } else {
            if (needsNotifications) {
                locationPermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            val repository = FamilySafetyApp.instance.repository
            repository.checkLocationReadiness()
            repository.refreshCurrentUserLocation()
        }
    }

    private fun launchLocationPermissionPrompt() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotifications = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasNotifications) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        locationPermissionLauncher.launch(permissions.toTypedArray())
    }
}
