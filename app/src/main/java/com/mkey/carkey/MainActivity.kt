package com.mkey.carkey

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.Calendar

private val Bg = Color(0xFF080B10)
private val Card = Color(0xFF12181F)
private val Card2 = Color(0xFF161D26)
private val Blue = Color(0xFF1C69D4)
private val BlueLight = Color(0xFF4A9EFF)
private val TextMain = Color(0xFFF2F6FC)
private val TextDim = Color(0xFF8A96A8)

class MainActivity : ComponentActivity() {

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private fun requestPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            need += Manifest.permission.BLUETOOTH_SCAN
            need += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            need += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) askPerms.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        KeyService.start(this)
        val prefs = Prefs(this)
        setContent { MKeyApp(prefs) }
    }
}

@Composable
fun MKeyApp(prefs: Prefs) {
    val status by KeyService.status
    var pkeOn by remember { mutableStateOf(prefs.pkeEnabled) }
    val cal = Calendar.getInstance()
    val hour = cal.get(Calendar.HOUR_OF_DAY)
    val day = hour in 6..17
    val bgRes = if (day) R.drawable.bg_day_clear else R.drawable.bg_night_clear

    MaterialTheme(colorScheme = darkColorScheme(primary = Blue, background = Bg, surface = Card)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF080B10), Color(0xFF070A0E))))
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp)
            ) {
                // Hero
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(238.dp)
                ) {
                    Image(
                        painter = painterResource(id = bgRes),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                    Image(
                        painter = painterResource(id = R.drawable.car_blue),
                        contentDescription = null,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth(0.86f)
                            .padding(bottom = 10.dp),
                        contentScale = ContentScale.Fit
                    )
                }

                // 状态
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Chip(if (status.ready) "已连接" else if (status.connected) "握手中" else "未连接", status.ready)
                    Chip("${status.rssi} dBm", false)
                    Chip(status.pkeText, false)
                }

                // 主按钮
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    BigButton("解锁", Blue, Modifier.weight(1f)) { KeyService.command(prefs.ctx, Sub.UNLOCK) }
                    BigButton("上锁", Card2, Modifier.weight(1f)) { KeyService.command(prefs.ctx, Sub.LOCK) }
                }

                Spacer(Modifier.height(12.dp))

                // 快捷
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SmallButton("尾箱", Modifier.weight(1f)) { KeyService.command(prefs.ctx, Sub.TRUNK) }
                    SmallButton("寻车", Modifier.weight(1f)) { KeyService.command(prefs.ctx, Sub.FIND) }
                    SmallButton("重连", Modifier.weight(1f)) { KeyService.start(prefs.ctx) }
                }

                Spacer(Modifier.height(16.dp))

                // PKE
                Column(
                    Modifier
                        .padding(horizontal = 20.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Card)
                        .padding(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("靠近解锁 / 远离上锁", color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("PKE 常驻后台，不用打开 App", color = TextDim, fontSize = 12.sp)
                        }
                        Switch(
                            checked = pkeOn,
                            onCheckedChange = {
                                pkeOn = it
                                prefs.pkeEnabled = it
                                KeyService.start(prefs.ctx)
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Blue)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("解锁 ${prefs.unlockMeters.toInt()} m 内 / 上锁 ${prefs.lockMeters.toInt()} m 外", color = TextDim, fontSize = 12.sp)
                }

                Spacer(Modifier.height(16.dp))

                // 日志
                Column(
                    Modifier
                        .padding(horizontal = 20.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Card)
                        .padding(16.dp)
                ) {
                    Text("运行日志", color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    if (status.logs.isEmpty()) {
                        Text("暂无日志", color = TextDim, fontSize = 12.sp)
                    } else {
                        status.logs.take(18).forEach { line ->
                            Text(line, color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(vertical = 1.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) Blue.copy(alpha = 0.22f) else Card)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(text, color = if (on) BlueLight else TextDim, fontSize = 12.sp)
    }
}

@Composable
private fun BigButton(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(64.dp),
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color)
    ) {
        Text(text, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SmallButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Card2)
    ) {
        Text(text, color = TextMain, fontSize = 14.sp)
    }
}