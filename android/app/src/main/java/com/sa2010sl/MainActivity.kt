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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider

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
        var isRecordingNote by remember { mutableStateOf(false) }
        var isPlayingNote by remember { mutableStateOf(false) }
        var selectedPersona by remember { mutableStateOf("Neutral") }
        var pendingAction by remember { mutableStateOf("call") }
        
        DisposableEffect(Unit) {
    NoteAudioService.onPlaybackFinished = { isPlayingNote = false }
    onDispose { NoteAudioService.onPlaybackFinished = null }
}

        val permissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            val micGranted = permissions[Manifest.permission.RECORD_AUDIO] == true
            if (micGranted) {
                if (pendingAction == "note") {
                    if (isActive) {
                        isActive = false
                        isTestMode = false
                        stopVoiceService()
                    }
                    isPlayingNote = false
                    isRecordingNote = startNoteRecording(selectedPersona)
                } else {
                    if (isRecordingNote) {
                        isRecordingNote = false
                        stopNoteRecording()
                    }
                    isActive = startVoiceService(selectedPersona)
                }
            } else {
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
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                // Header
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 12.dp)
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
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "For WhatsApp & Telegram Calls & Voice Notes",
                        fontSize = 13.sp,
                        color = Color.Gray
                    )
                }

                // Voice Profile Selector
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Select Voice Profile",
                        fontSize = 18.sp,
                        color = Color.White,
                        modifier = Modifier.padding(bottom = 12.dp)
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
                                if (isRecordingNote) updateNotePersona(p)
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
                                if (isRecordingNote) updateNotePersona(p)
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        PersonaButton("Neutral", selectedPersona == "Neutral") {
                            selectedPersona = "Neutral"
                            if (isActive) updatePersona("Neutral")
                            if (isRecordingNote) updateNotePersona("Neutral")
                        }
                    }
                }

                // Section 1: Live Call Mode
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "1. Live Call Mode",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.LightGray,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )

                    Button(
                        onClick = {
                            if (!isActive) {
                                val hasMicPermission = ContextCompat.checkSelfPermission(
                                    this@MainActivity,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED

                                if (hasMicPermission) {
                                    if (isRecordingNote) {
                                        isRecordingNote = false
                                        stopNoteRecording()
                                    }
                                    isActive = startVoiceService(selectedPersona)
                                } else {
                                    pendingAction = "call"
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
                        modifier = Modifier.size(96.dp),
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

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = if (isActive) "Live voice changer active" else "Tap to activate call mode",
                        fontSize = 13.sp,
                        color = if (isActive) Color(0xFF00F2FE) else Color.Gray
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            if (!isActive) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Nyalakan tombol ON dulu untuk tes langsung",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                isTestMode = !isTestMode
                                setTestMode(isTestMode)
                                val msg = if (isTestMode) {
                                    "Mode tes aktif (disarankan pakai headset)"
                                } else {
                                    "Mode tes dimatikan"
                                }
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isTestMode) Color(0xFF00A896) else Color(0xFF262629)
                        )
                    ) {
                        Text(
                            text = if (isTestMode) "Stop Live Test" else "Live Test (Hear Yourself)",
                            color = Color.White,
                            fontSize = 13.sp
                        )
                    }
                }

                HorizontalDivider(color = Color(0xFF242428))

                // Section 2: Voice Note Studio & WhatsApp Share
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(bottom = 16.dp)
                ) {
                    Text(
                        text = "2. Voice Note Preview & Share",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.LightGray,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        // Record / Stop Note Button
                        Button(
                            onClick = {
                                if (!isRecordingNote) {
                                    val hasMicPermission = ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED

                                    if (hasMicPermission) {
                                        if (isActive) {
                                            isActive = false
                                            isTestMode = false
                                            stopVoiceService()
                                        }
                                        isPlayingNote = false
                                        isRecordingNote = startNoteRecording(selectedPersona)
                                    } else {
                                        pendingAction = "note"
                                        val neededPermissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
                                        }
                                        permissionLauncher.launch(neededPermissions.toTypedArray())
                                    }
                                } else {
                                    isRecordingNote = false
                                    stopNoteRecording()
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Rekaman tersimpan! Tekan Putar untuk mendengar.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRecordingNote) Color(0xFFE53935) else Color(0xFF2A2A30)
                            )
                        ) {
                            Text(
                                text = if (isRecordingNote) "Stop Rekam" else "Rekam Note",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }

                        // Play / Stop Preview Button
                        Button(
                            onClick = {
                                if (isRecordingNote) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Hentikan rekaman dulu sebelum memutar",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    return@Button
                                }
                                val file = NoteAudioService.getLatestVoiceNoteFile(this@MainActivity)
                                if (!file.exists() || file.length() <= 44L) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Belum ada rekaman Voice Note",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    isPlayingNote = !isPlayingNote
                                    if (isPlayingNote) {
                                        playNotePreview()
                                    } else {
                                        stopNotePreview()
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isPlayingNote) Color(0xFF00897B) else Color(0xFF2A2A30)
                            )
                        ) {
                            Text(
                                text = if (isPlayingNote) "Stop Putar" else "Putar Hasil",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Share to WhatsApp / Telegram Button
                    Button(
                        onClick = {
                            if (isRecordingNote) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Tekan Stop Rekam terlebih dahulu sebelum mengirim",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                shareVoiceNoteToWhatsApp()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF25D366)
                        )
                    ) {
                        Text(
                            text = "Kirim Voice Note ke WhatsApp",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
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
            modifier = Modifier.height(44.dp)
        ) {
            Text(text)
        }
    }

    // --- CallAudioService Helpers ---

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

    // --- NoteAudioService Helpers ---

    private fun startNoteRecording(persona: String): Boolean {
        return try {
            val intent = Intent(this, NoteAudioService::class.java).apply {
                action = NoteAudioService.ACTION_START_RECORD
                putExtra(NoteAudioService.EXTRA_PERSONA, persona)
            }
            ContextCompat.startForegroundService(this, intent)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Gagal mulai merekam: ${e.message}", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun stopNoteRecording() {
        try {
            val intent = Intent(this, NoteAudioService::class.java).apply {
                action = NoteAudioService.ACTION_STOP_RECORD
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun updateNotePersona(persona: String) {
        try {
            val intent = Intent(this, NoteAudioService::class.java).apply {
                action = NoteAudioService.ACTION_SET_PERSONA
                putExtra(NoteAudioService.EXTRA_PERSONA, persona)
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun playNotePreview() {
        try {
            val intent = Intent(this, NoteAudioService::class.java).apply {
                action = NoteAudioService.ACTION_PLAY_NOTE
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun stopNotePreview() {
        try {
            val intent = Intent(this, NoteAudioService::class.java).apply {
                action = NoteAudioService.ACTION_STOP_PLAY
            }
            startService(intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun shareVoiceNoteToWhatsApp() {
        val file = NoteAudioService.getLatestVoiceNoteFile(this)
        if (!file.exists() || file.length() <= 44L) {
            Toast.makeText(
                this,
                "Rekam Voice Note dulu sebelum dibagikan",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        try {
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/wav"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Kirim Voice Note ke..."))
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Gagal membagikan file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
