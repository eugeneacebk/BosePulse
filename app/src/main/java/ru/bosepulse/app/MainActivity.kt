package ru.bosepulse.app

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val Bg = Color(0xFF090B14)
private val Panel = Color(0xFF171B2B)
private val Cyan = Color(0xFF35E6F2)
private val Purple = Color(0xFFB45CFF)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = PulsePrefs.load(this)
        if (cfg.autoCallSync && cfg.currentAudioPath.isNotEmpty()) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, PulseService::class.java).apply { action = PulseService.ACTION_STANDBY }
                )
            } catch (_: Exception) {
            }
        }
        setContent { BosePulseScreen() }
    }
}

@Composable
private fun BosePulseScreen() {
    val context = LocalContext.current
    var cfg by remember { mutableStateOf(PulsePrefs.load(context)) }
    var waveformData by remember { mutableStateOf<TrackWaveformData?>(null) }

    val liveBeat by PulseService.liveBeatIntensity.collectAsState()
    val isTestPlaying by PulseService.isTestPlaying.collectAsState()
    val pulseScale by animateFloatAsState(
        targetValue = 1f + liveBeat * 0.45f,
        animationSpec = tween(durationMillis = 70),
        label = "beatScale"
    )

    var status by remember {
        mutableStateOf(
            if (cfg.currentAudioPath.isNotEmpty()) "Готов • Профиль: ${cfg.activeProfile}"
            else "Выберите MP3 в один из 3 слотов"
        )
    }

    val eqPresets = listOf(
        "Пользовательский" to intArrayOf(0, 0, 0, 0, 0),
        "Bose 2.1 Signature" to intArrayOf(5, 2, 0, 2, 4),
        "Ровный" to intArrayOf(0, 0, 0, 0, 0),
        "Бас (Сабвуфер)" to intArrayOf(8, 5, 1, 0, 0),
        "Поп" to intArrayOf(2, 4, 5, 2, 1),
        "Рок" to intArrayOf(5, 3, -1, 3, 5),
        "Классика" to intArrayOf(3, 2, 0, 2, 4),
        "Вокал" to intArrayOf(-2, 0, 3, 5, 2),
        "Электроника" to intArrayOf(6, 3, 0, 3, 5)
    )
    var presetMenu by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cfg.currentAudioPath, cfg.sensitivity, cfg.bassOnly) {
        val path = cfg.currentAudioPath
        if (path.isNotEmpty() && File(path).exists()) {
            waveformData = withContext(Dispatchers.IO) {
                BeatAnalyzer.buildWaveformPreview(context, Uri.fromFile(File(path)), cfg.sensitivity, cfg.bassOnly)
            }
        } else {
            waveformData = null
        }
    }

    fun updateAndSave(newCfg: BosePulseConfig, markAsCustom: Boolean = false) {
        val finalCfg = if (markAsCustom) newCfg.copy(activeProfile = "Пользовательский") else newCfg
        cfg = finalCfg
        PulsePrefs.save(context, finalCfg)
    }

    fun startPulseService(serviceAction: String) {
        PulsePrefs.save(context, cfg)
        val intent = Intent(context, PulseService::class.java).apply { action = serviceAction }
        try {
            ContextCompat.startForegroundService(context, intent)
            status = when (serviceAction) {
                PulseService.ACTION_START -> "Тест запущен"
                else -> "Фоновый перехват активен • Профиль: ${cfg.activeProfile}"
            }
        } catch (e: Exception) {
            status = "Ошибка запуска службы: ${e.message}"
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            var displayName = "Рингтон.mp3"
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) displayName = cursor.getString(idx)
            }
            val slot = cfg.activeSlot
            val copiedPath = PulsePrefs.importAudioToSlot(context, uri, slot)
            if (copiedPath != null) {
                val newPaths = cfg.slotPaths.toMutableList().also { it[slot] = copiedPath }
                val newNames = cfg.slotNames.toMutableList().also { it[slot] = displayName }
                updateAndSave(cfg.copy(slotPaths = newPaths, slotNames = newNames, startOffsetSec = 0))
                status = "Трек сохранён в Слот ${slot + 1}"
            } else {
                status = "Не удалось скопировать аудиофайл"
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val cameraGranted = !cfg.flashEnabled || result[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cfg.flashEnabled && !cameraGranted) {
            updateAndSave(cfg.copy(flashEnabled = false))
            status = "Доступ к камере не выдан. Вспышка отключена."
        }
        pendingAction?.let { act ->
            pendingAction = null
            startPulseService(act)
        }
    }

    fun requestPermissionsAndRun(actionToRun: String) {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.READ_PHONE_STATE)
            }
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (cfg.flashEnabled && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (needed.isEmpty()) startPulseService(actionToRun)
        else {
            pendingAction = actionToRun
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Cyan, secondary = Purple, background = Bg, surface = Panel)) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF15142B), Bg, Color(0xFF090D19))))) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(if (liveBeat > 0.05f) Cyan.copy(alpha = 0.25f) else Panel)
                            .border(1.5.dp, if (liveBeat > 0.05f) Cyan else Purple, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.GraphicEq, null, tint = Cyan, modifier = Modifier.size(26.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("BosePulse", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black, color = Color.White)
                        Text("2.1 ULTIMATE  •  POCO F9 ULTRA / BOSE", style = MaterialTheme.typography.labelSmall, color = Cyan)
                    }
                    Icon(Icons.Default.Bolt, null, tint = Purple, modifier = Modifier.size(28.dp))
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val row1 = listOf("Улица", "Дом")
                    val row2 = listOf("Тихий офис", "Пользовательский")
                    listOf(row1, row2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            pair.forEach { prof ->
                                val selected = cfg.activeProfile == prof
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (selected) Cyan.copy(alpha = 0.20f) else Panel)
                                        .border(1.dp, if (selected) Cyan else Color.White.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
                                        .clickable {
                                            cfg = PulsePrefs.applyProfileByName(context, prof)
                                            status = "Активирован профиль «$prof»"
                                        }
                                        .padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = prof,
                                        color = if (selected) Cyan else Color.White,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }
                    }
                }

                Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("БИБЛИОТЕКА РИНГТОНОВ (3 СЛОТА)", color = Cyan, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            (0..2).forEach { idx ->
                                val active = cfg.activeSlot == idx
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (active) Purple.copy(alpha = 0.28f) else Bg)
                                        .border(1.dp, if (active) Purple else Color.White.copy(alpha = 0.1f), RoundedCornerShape(12.dp))
                                        .clickable {
                                            updateAndSave(cfg.copy(activeSlot = idx, startOffsetSec = 0))
                                            status = "Выбран Слот ${idx + 1}"
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        "Слот ${idx + 1}",
                                        color = if (active) Color.White else Color.Gray,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }

                        Text(cfg.currentTrackName, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)

                        val wf = waveformData
                        if (wf != null && wf.durationMs > 0L) {
                            val maxOffsetSec = ((wf.durationMs / 1000L) - 2L).coerceIn(1L, 60L).toFloat()
                            Text("Нажмите на волну, чтобы задать старт рингтона:", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Bg)
                                    .pointerInput(wf) {
                                        detectTapGestures { tapOffset ->
                                            val ratio = (tapOffset.x / size.width).coerceIn(0f, 1f)
                                            val tappedSec = ((ratio * wf.durationMs) / 1000f).toInt().coerceIn(0, maxOffsetSec.toInt())
                                            updateAndSave(cfg.copy(startOffsetSec = tappedSec))
                                        }
                                    }
                            ) {
                                val barCount = wf.peaks.size
                                val barW = (size.width / barCount) * 0.65f
                                val step = size.width / barCount
                                val startRatio = (cfg.startOffsetSec * 1000f / wf.durationMs).coerceIn(0f, 1f)

                                wf.peaks.forEachIndexed { i, amp ->
                                    val barRatio = i.toFloat() / barCount
                                    val h = (size.height * 0.72f * amp).coerceAtLeast(6f)
                                    val color = if (barRatio >= startRatio) Cyan.copy(alpha = 0.75f) else Color.DarkGray
                                    drawRoundRect(
                                        color = color,
                                        topLeft = Offset(i * step + 2f, (size.height - h) / 2f),
                                        size = Size(barW, h),
                                        cornerRadius = CornerRadius(4f, 4f)
                                    )
                                }
                                val markerX = startRatio * size.width
                                drawLine(
                                    color = Color(0xFFFF3D00),
                                    start = Offset(markerX, 0f),
                                    end = Offset(markerX, size.height),
                                    strokeWidth = 4f
                                )
                            }
                            Row {
                                Text("Старт воспроизведения: ${cfg.startOffsetSec} сек", color = Cyan, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                Text("Длина: ${wf.durationMs / 1000} сек", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                            }
                        }

                        Button(onClick = { filePicker.launch(arrayOf("audio/mpeg", "audio/*")) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(6.dp)); Text("Загрузить MP3 в Слот ${cfg.activeSlot + 1}")
                        }

                        Button(
                            onClick = {
                                if (cfg.currentAudioPath.isEmpty()) status = "Сначала загрузи MP3 в выбранный слот"
                                else requestPermissionsAndRun(PulseService.ACTION_START)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = cfg.currentAudioPath.isNotEmpty()
                        ) {
                            Icon(Icons.Default.Favorite, null); Spacer(Modifier.width(8.dp))
                            Text(if (isTestPlaying) "ПЕРЕЗАПУСТИТЬ ТЕСТ" else "ТЕСТ: ЗВУК + ВИБРАЦИЯ + ВСПЫШКА")
                        }

                        OutlinedButton(
                            onClick = {
                                context.startService(Intent(context, PulseService::class.java).apply {
                                    action = PulseService.ACTION_STOP_PLAYBACK
                                })
                                status = "Тест остановлен. Фоновый перехват активен."
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Icon(Icons.Default.Stop, null); Text("Остановить тест") }
                    }
                }

                SectionCard("ЗВОНКИ, БЕЗЗВУЧНЫЙ РЕЖИМ И РАСПИСАНИЕ", Icons.Default.PhoneInTalk) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Автозапуск при входящем звонке", color = Color.White)
                            Text("Переключайте профили прямо из шторки HyperOS", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.autoCallSync, onCheckedChange = {
                            updateAndSave(cfg.copy(autoCallSync = it))
                            if (it && cfg.currentAudioPath.isNotEmpty()) requestPermissionsAndRun(PulseService.ACTION_STANDBY)
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Ритмичная вибрация в беззвучном режиме", color = Color.White)
                            Text("Сохраняет такт и вспышку в режиме «Вибрация»", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.silentVibrateSync, onCheckedChange = {
                            updateAndSave(cfg.copy(silentVibrateSync = it))
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Плавное нарастание громкости (Fade-In)", color = Color.White)
                            Text("Мягкий старт от 20% до 100% за 2.5 секунды", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.fadeInEnabled, onCheckedChange = {
                            updateAndSave(cfg.copy(fadeInEnabled = it))
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Ночной режим (23:00 — 07:30)", color = Color.White)
                            Text("Автоматически отключает вспышку и смягчает вибрацию ночью", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.nightScheduleEnabled, onCheckedChange = {
                            updateAndSave(cfg.copy(nightScheduleEnabled = it))
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Максимум вибрации на зарядке / в авто", color = Color.White)
                            Text("Усиливает импульс, когда смартфон на зарядке или подключён к авто", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.boostOnChargeOrCar, onCheckedChange = {
                            updateAndSave(cfg.copy(boostOnChargeOrCar = it))
                        })
                    }
                }

                SectionCard("ТАКТИЛЬНАЯ ФИЗИКА (X-AXIS WAVEFORM)", Icons.Default.Vibration) {
                    SettingSlider("Сила вибрации", cfg.strength, "Мягко", "Максимум") {
                        updateAndSave(cfg.copy(strength = it), markAsCustom = true)
                    }
                    SettingSlider("Чувствительность ритма", cfg.sensitivity, "Только сильные удары", "Улавливать детали") {
                        updateAndSave(cfg.copy(sensitivity = it), markAsCustom = true)
                    }
                    SettingSlider("Длительность импульса", (cfg.pulseMs - 20f) / 180f, "20 мс", "200 мс") {
                        updateAndSave(cfg.copy(pulseMs = (20f + it * 180f).toInt()), markAsCustom = true)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Волновой сабвуфер (Waveform)", color = Color.White)
                            Text("Глубокий бас с затуханием + резкий щелчок на перкуссии", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.waveformSubBass, onCheckedChange = {
                            updateAndSave(cfg.copy(waveformSubBass = it))
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Только низкие частоты (бас)", color = Color.White)
                            Text("Игнорировать высокие инструменты, бить только в бочку", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.bassOnly, onCheckedChange = {
                            updateAndSave(cfg.copy(bassOnly = it), markAsCustom = true)
                        })
                    }
                }

                SectionCard("SOUND BY BOSE 2.1 / ЭКВАЛАЙЗЕР", Icons.Default.Equalizer) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Аудиосистема 2.1 Sound by Bose", color = Color.White)
                            Text("Выделение канала сабвуфера (.1)", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.bose21Enabled, onCheckedChange = {
                            updateAndSave(cfg.copy(bose21Enabled = it))
                        })
                    }
                    if (cfg.bose21Enabled) {
                        SettingSlider("Уровень сабвуфера (.1 Sub)", cfg.bassBoost / 1000f, "0%", "100%") {
                            updateAndSave(cfg.copy(bassBoost = (it * 1000).toInt().coerceIn(0, 1000)), markAsCustom = true)
                        }
                    }

                    Box {
                        OutlinedButton(onClick = { presetMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("Предустановка: ${cfg.selectedPreset}", modifier = Modifier.weight(1f))
                            Icon(Icons.Default.ArrowDropDown, null)
                        }
                        DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                            eqPresets.forEach { (name, values) ->
                                DropdownMenuItem(text = { Text(name) }, onClick = {
                                    presetMenu = false
                                    updateAndSave(cfg.copy(selectedPreset = name, eqBands = values.copyOf()))
                                })
                            }
                        }
                    }

                    val bandNames = listOf(
                        "60 Гц · Саб-бас",
                        "230 Гц · Мидбас",
                        "910 Гц · Середина",
                        "3,6 кГц · Верхняя середина",
                        "14 кГц · Высокие частоты"
                    )
                    bandNames.forEachIndexed { index, name ->
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(name, color = Color.White, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text("${if (cfg.eqBands[index] > 0) "+" else ""}${cfg.eqBands[index]} дБ", color = Cyan, style = MaterialTheme.typography.labelMedium)
                            }
                            Slider(
                                value = cfg.eqBands[index].toFloat(),
                                onValueChange = { value ->
                                    val nextBands = cfg.eqBands.copyOf().also { it[index] = value.toInt() }
                                    updateAndSave(cfg.copy(eqBands = nextBands, selectedPreset = "Пользовательский"))
                                },
                                valueRange = -12f..12f,
                                colors = SliderDefaults.colors(thumbColor = Cyan, activeTrackColor = Cyan)
                            )
                        }
                    }
                }

                SectionCard("СВЕТОМУЗЫКА 2.0 И ЗАЩИТА LED", Icons.Default.FlashOn) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Вспышка в такт", color = Color.White)
                            Text("Автоотключение при заряде ниже 15% и через 30с звонка", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = cfg.flashEnabled, onCheckedChange = {
                            updateAndSave(cfg.copy(flashEnabled = it), markAsCustom = true)
                            if (it) requestPermissionsAndRun(PulseService.ACTION_STANDBY)
                        })
                    }
                    if (cfg.flashEnabled) {
                        Text("Режим вспышки:", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("Пульс", "Двойной строб", "Маяк (после 15с)").forEach { pat ->
                                val sel = cfg.flashPattern == pat
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (sel) Purple.copy(alpha = 0.25f) else Bg)
                                        .border(1.dp, if (sel) Purple else Color.White.copy(alpha = 0.1f), RoundedCornerShape(10.dp))
                                        .clickable { updateAndSave(cfg.copy(flashPattern = pat), markAsCustom = true) }
                                        .padding(vertical = 8.dp, horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(pat, color = if (sel) Color.White else Color.Gray, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Защита кармана (датчик приближения)", color = Color.White)
                                Text("Не мигать в кармане или экраном вниз", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(checked = cfg.smartPocketGuard, onCheckedChange = {
                                updateAndSave(cfg.copy(smartPocketGuard = it))
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Не мигать в «Не беспокоить» и в наушниках", color = Color.White)
                                Text("Учитывает DND и Bluetooth-гарнитуру", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(checked = cfg.respectDndAndHeadset, onCheckedChange = {
                                updateAndSave(cfg.copy(respectDndAndHeadset = it))
                            })
                        }
                    }
                }

                SectionCard("СИСТЕМНЫЕ ВОЗМОЖНОСТИ HYPEROS", Icons.Default.Settings) {
                    Button(
                        onClick = {
                            val path = cfg.currentAudioPath
                            if (path.isEmpty()) status = "Сначала загрузи MP3"
                            else if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(context)) {
                                status = "Разреши изменение системных настроек и снова нажми кнопку"
                                context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")))
                            } else {
                                try {
                                    val values = ContentValues().apply {
                                        put(MediaStore.MediaColumns.DISPLAY_NAME, "BosePulse_24_${System.currentTimeMillis()}.mp3")
                                        put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
                                        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Ringtones")
                                        put(MediaStore.Audio.Media.IS_RINGTONE, 1)
                                    }
                                    val dest = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                                        ?: throw IllegalStateException("Не удалось создать файл рингтона")
                                    File(path).inputStream().use { input ->
                                        context.contentResolver.openOutputStream(dest).use { output ->
                                            if (output == null) throw IllegalStateException("Нет доступа к аудиофайлу")
                                            input.copyTo(output)
                                        }
                                    }
                                    RingtoneManager.setActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE, dest)
                                    status = "Выбранный MP3 установлен системным рингтоном"
                                } catch (e: Exception) {
                                    status = "Не удалось назначить рингтон: ${e.message}"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = cfg.currentAudioPath.isNotEmpty()
                    ) {
                        Icon(Icons.Default.CheckCircle, null); Spacer(Modifier.width(8.dp)); Text("Установить MP3 системным рингтоном")
                    }

                    OutlinedButton(
                        onClick = {
                            val pm = context.getSystemService(PowerManager::class.java)
                            if (Build.VERSION.SDK_INT >= 23 && !pm.isIgnoringBatteryOptimizations(context.packageName)) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                                    )
                                } catch (_: Exception) {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            } else {
                                status = "Оптимизация батареи уже отключена"
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.BatteryChargingFull, null); Spacer(Modifier.width(8.dp)); Text("Отключить ограничение батареи HyperOS")
                    }
                }

                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF10232D)), shape = RoundedCornerShape(16.dp)) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Info, null, tint = Cyan)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Состояние", color = Cyan, fontWeight = FontWeight.Bold)
                            Text(status, color = Color.White, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = Purple)
                Spacer(Modifier.width(8.dp))
                Text(title, color = Color.White, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

@Composable
private fun SettingSlider(title: String, value: Float, low: String, high: String, onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(title, color = Color.White, modifier = Modifier.weight(1f))
            Text("${(value * 100).toInt()}%", color = Cyan)
        }
        Slider(
            value = value.coerceIn(0f, 1f),
            onValueChange = onChange,
            colors = SliderDefaults.colors(thumbColor = Cyan, activeTrackColor = Cyan)
        )
        Row {
            Text(low, color = Color.Gray, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            Text(high, color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        }
    }
}
