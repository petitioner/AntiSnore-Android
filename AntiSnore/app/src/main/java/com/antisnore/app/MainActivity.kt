package com.antisnore.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

private val Bg = Color(0xFF0B1020)
private val Panel = Color(0xFF151D32)
private val Mint = Color(0xFF75E0C1)
private val Muted = Color(0xFF9AA8C2)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AntiSnoreApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AntiSnoreApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("antisnore", 0) }
    var running by remember { mutableStateOf(SnoreMonitorService.isRunning) }
    var duration by remember { mutableFloatStateOf(prefs.getFloat("duration", 3f)) }
    var volume by remember { mutableFloatStateOf(prefs.getFloat("volume", -32f)) }
    var frequency by remember { mutableFloatStateOf(prefs.getFloat("frequency", 3f)) }
    var vibration by remember { mutableFloatStateOf(prefs.getFloat("vibration", 1f)) }
    var cooldown by remember { mutableFloatStateOf(prefs.getFloat("cooldown", 10f)) }
    var mode by remember { mutableStateOf(prefs.getString("mode", "AND") ?: "AND") }
    var events by remember { mutableIntStateOf(prefs.getInt("events", 0)) }
    var totalSecs by remember { mutableIntStateOf(prefs.getInt("totalSecs", 0)) }
    var level by remember { mutableFloatStateOf(0f) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val ok = grants[Manifest.permission.RECORD_AUDIO] == true
        if (ok) {
            ContextCompat.startForegroundService(context, Intent(context, SnoreMonitorService::class.java).setAction(SnoreMonitorService.ACTION_START))
            running = true
        }
    }
    fun save() {
        prefs.edit().putFloat("duration", duration).putFloat("volume", volume).putFloat("frequency", frequency)
            .putFloat("vibration", vibration).putFloat("cooldown", cooldown).putString("mode", mode).apply()
    }
    fun start() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            ContextCompat.startForegroundService(context, Intent(context, SnoreMonitorService::class.java).setAction(SnoreMonitorService.ACTION_START)); running = true
        } else permissionLauncher.launch(permissions.toTypedArray())
    }
    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Panel, primary = Mint, onBackground = Color.White, onSurface = Color.White)) {
        Scaffold(containerColor = Bg, topBar = { TopAppBar(title = { Text("AntiSnore", fontWeight = FontWeight.Bold) }, navigationIcon = { Icon(Icons.Default.Bedtime, null, tint = Mint, modifier = Modifier.padding(start = 16.dp)) }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Bg, titleContentColor = Color.White)) }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(24.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (running) "正在监测" else "准备就绪", color = if (running) Mint else Muted, style = MaterialTheme.typography.titleMedium)
                        Icon(if (running) Icons.Default.Mic else Icons.Default.MicOff, null, tint = if (running) Mint else Muted, modifier = Modifier.size(48.dp))
                        Text(if (running) "麦克风正在分析环境声音" else "开始前请将手机放在床头附近", color = Muted)
                        Button(onClick = { if (running) { context.startService(Intent(context, SnoreMonitorService::class.java).setAction(SnoreMonitorService.ACTION_STOP)); running = false } else { save(); start() } }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = if (running) Color(0xFF39445B) else Mint, contentColor = if (running) Color.White else Color(0xFF07131A))) {
                            Text(if (running) "停止监测" else "开始整夜监测", fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCard("鼾声事件", events.toString(), Modifier.weight(1f))
                    StatCard("累计监测", "${totalSecs / 60} 分钟", Modifier.weight(1f))
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Settings, null, tint = Mint); Spacer(Modifier.width(8.dp)); Text("触发阈值", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
                        Text("判断模式", color = Muted)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { mode = "AND"; save() },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (mode == "AND") Mint else Panel
                                )
                            ) {
                                Text("全部满足 AND")
                            }
                            Button(
                                onClick = { mode = "OR"; save() },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (mode == "OR") Mint else Panel
                                )
                            ) {
                                Text("任一满足 OR")
                            }
                        }
                        SettingSlider("最短鼾声持续时间", "${duration.toInt()} 秒", duration, 1f..10f, "duration") { duration = it; save() }
                        SettingSlider("音量阈值（相对 dBFS）", "${volume.toInt()} dBFS", volume, -55f..-10f, "volume") { volume = it; save() }
                        SettingSlider("每分钟鼾声次数", "${frequency.toInt()} 次/分钟", frequency, 1f..10f, "frequency") { frequency = it; save() }
                        Divider(color = Color(0xFF2A3550))
                        SettingSlider("每次振动时长", "${vibration.toInt()} 秒", vibration, 1f..5f, "vibration") { vibration = it; save() }
                        SettingSlider("振动冷却时间", "${cooldown.toInt()} 秒", cooldown, 3f..60f, "cooldown") { cooldown = it; save() }
                    }
                }
                Text("工作原理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("应用使用声音强度、低频能量比例和事件持续时间估算鼾声。检测在手机本地完成，默认不保存录音。音量以 dBFS 相对值表示，并非经专业声级计校准的真实 dB SPL。", color = Muted, style = MaterialTheme.typography.bodySmall)
                Text("提示：本应用是行为提醒工具，不能诊断或治疗睡眠呼吸暂停。若有憋醒、呼吸暂停或明显白天嗜睡，请咨询医生。", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable private fun StatCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) { Column(Modifier.padding(16.dp)) { Text(title, color = Muted); Text(value, style = MaterialTheme.typography.titleLarge, color = Mint, fontWeight = FontWeight.Bold) } }
}

@Composable private fun SettingSlider(title: String, valueLabel: String, value: Float, range: ClosedFloatingPointRange<Float>, key: String, onChange: (Float) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(title, color = Color.White); Text(valueLabel, color = Mint, fontWeight = FontWeight.SemiBold) }
        Slider(value = value, onValueChange = onChange, valueRange = range, steps = 0)
    }
}
