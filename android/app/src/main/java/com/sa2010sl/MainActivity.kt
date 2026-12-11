package com.sa2010sl

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private var isServiceRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF9D50BB),
                    background = Color(0xFF0A0A0C)
                )
            ) {
                VoiceChangerScreen()
            }
        }
    }

    @Composable
    fun VoiceChangerScreen() {
        var isActive by remember { mutableStateOf(isServiceRunning) }
        var isTestMode by remember { mutableStateOf(false) }
        var selectedPersona by remember { mutableStateOf("Neutral") }

        val permissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            val micGranted = permissions[Manifest.permission.RECORD_AUDIO] == true
            if (micGranted) {
                isActive = startVoiceService(selectedPersona)
            } else {
                isActive = false
                Toast.makeText(
                    this@MainActivity,
                    "Izin mikrofon wajib diaktifkan agar pengubah suara bekerja",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 48.dp)
                ) {
                    Text(
                        text = "CALL VOICE",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "CHANGER",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "For WhatsApp & Telegram Calls",
                        fontSize = 14.sp,
                        color = Color.Gray
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Select Voice Profile",
                        fontSize = 18.sp,
                        color = Color.White,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )

                    Text(
                        text = "Male Variations",
                        color = Color.Gray,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 12.dp)
                    ) {
                        listOf("MV1", "MV2", "MV3", "MV4").forEach { p ->
                            PersonaSmallButton(p, selectedPersona.equals(p, ignoreCase = true)) {
                                selectedPersona = p
                                if (isActive) updatePersona(p)
                            }
                        }
                    }

                    Text(
                        text = "Female Variations",
                        color = Color.Gray,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 12.dp)
                    ) {
                        listOf("FV1", "FV2", "FV3", "FV4").forEach { p ->
                            PersonaSmallButton(p, selectedPersona.equals(p, ignoreCase = true)) {
                                selectedPersona = p
                                if (isActive) updatePersona(p)
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        PersonaButton("Neutral", selectedPersona == "Neutral") {
                            selectedPersona = "Neutral"
                            if (isActive) updatePersona("Neutral")
                        }
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(bottom = 48.dp)
                ) {
                    Button(
                        onClick = {
                            if (!isActive) {
                                val hasMicPermission = ContextCompat.checkSelfPermission(
                                    this@MainActivity,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED

                                if (hasMicPermission) {
                                    isActive = startVoiceService(selectedPersona)
                                } else {
                                    val neededPermissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    permissionLauncher.launch(neededPermissions.toTypedArray())
                                }
                            } else {
                                isActive = false
                                isTestMode = false
                                stopVoiceService()
                            }
                        },
                        modifier = Modifier.size(100.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isActive) Color(0xFFFF4B2B) else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(
                            text = if (isActive) "ON" else "OFF",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = if (isActive) "Voice changer is active" else "Tap to activate",
                        color = if (isActive) Color(0xFF00F2FE) else Color.Gray
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Button(
                        onClick = {
                            if (!isActive) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Nyalakan tombol ON terlebih dahulu untuk mengetes suara",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                isTestMode = !isTestMode
                                setTestMode(isTestMode)
                                val msg = if (isTestMode) {
                                    "Mode tes aktif: bicaralah sekarang (disarankan pakai headset)"
                                } else {
                                    "Mode tes dimatikan"
                                }
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isTestMode) Color(0xFF00A896) else Color(0xFF333333)
                        )
                    ) {
                        Text(
                            text = if (isTestMode) "Stop Test Output" else "Test Output (Hear Yourself)",
                            color = Color.White
                        )
                    }
                }
            }
        }
    }

    @Composable
    fun PersonaSmallButton(text: String, selected: Boolean, onClick: () -> Unit) {
        Button(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (selected) MaterialTheme.colorScheme.primary else Color(0xFF1A1A1C),
                contentColor = Color.White
            ),
            modifier = Modifier.height(36.dp),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text(text, fontSize = 12.sp)
        }
    }

    @Composable
    fun PersonaButton(text: String, selected: Boolean, onClick: () -> Unit) {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (selected) MaterialTheme.colorScheme.primary else Color(0xFF1A1A1C),
                contentColor = Color.White
            ),
            modifier = Modifier.height(48.dp)
        ) {
            Text(text)
        }
    }

    private fun startVoiceService(persona: String): Boolean {
        return try {
            val intent = Intent(this, CallAudioService::class.java).apply {
                action = CallAudioService.ACTION_START
                putExtra(CallAudioService.EXTRA_PERSONA, persona)
            }
            ContextCompat.startForegroundService(this, intent)
            isServiceRunning = true
            true
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Gagal memulai service: ${e.message}", Toast.LENGTH_LONG).show()
            isServiceRunning = false
            false
        }
    }

    private fun stopVoiceService() {
        try {
            val intent = Intent(this, CallAudioService::class.java).apply {
                action = CallAudioService.ACTION_STOP
            }
            startService(intent)
            isServiceRunning = false
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun updatePersona(persona: String) {
        try {
            val intent = Intent(this, CallAudioService::class.java).apply {
                action = CallAudioService.ACTION_SET_PERSONA
                putExtra(CallAudioService.EXTRA_PERSONA, persona)
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setTestMode(enabled: Boolean) {
        try {
            val intent = Intent(this, CallAudioService::class.java).apply {
                action = CallAudioService.ACTION_SET_TEST_MODE
                putExtra(CallAudioService.EXTRA_TEST_MODE, enabled)
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
