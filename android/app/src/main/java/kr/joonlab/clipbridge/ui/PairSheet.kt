package kr.joonlab.clipbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.joonlab.clipbridge.PairClient
import kr.joonlab.clipbridge.PairInfo
import kr.joonlab.clipbridge.PairUri

/**
 * «맥과 페어링» 창. 맥에서 clipbridge-pair 가 띄운 QR 을 읽거나, 맥 주소와 코드를 직접 넣는다.
 * 어느 쪽이든 맥에 한 번 확인 요청(POST /pair)을 보내고, 성공하면 토큰을 Keystore 로 암호화해 저장한다.
 */
@Composable
fun PairSheet(onDone: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var manual by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var cameraOk by remember {
        mutableStateOf(ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var cameraBroken by remember { mutableStateOf(false) }
    // QR 을 한 번 읽으면 멈춘다. 계속 읽으면 실패한 코드로 맥에 여러 번 묻게 되고, 맥은 5번 틀리면 페어링을 닫는다.
    var scanHeld by remember { mutableStateOf(false) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        cameraOk = ok
        if (!ok) manual = true
    }
    var hostField by remember { mutableStateOf("") }
    var codeField by remember { mutableStateOf("") }

    fun submit(info: PairInfo) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { PairClient.confirm(ctx, info) }
            busy = false
            when (r) {
                is PairClient.Result.Ok -> onDone()
                is PairClient.Result.Fail -> error = r.message to r.raw
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(18.dp))
                .background(P.bg).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("맥과 페어링", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = P.text, modifier = Modifier.weight(1f))
                IconBtn("x", "닫기", { if (!busy) onClose() })
            }
            Text("맥의 터미널에서 clipbridge-pair 를 실행하면 QR 과 8자리 코드가 나와요. 코드는 2분 동안 한 번만 쓸 수 있어요.",
                fontSize = 13.5.sp, lineHeight = 20.sp, color = P.dim)

            if (!manual) {
                when {
                    !cameraOk -> NoticeBox(P.accent, "camera", "QR 을 읽으려면 카메라가 필요해요",
                        "사진은 저장하지 않고, 화면 안에서 QR 만 읽어요.") {
                        Btn("카메라 허용", { askCamera.launch(Manifest.permission.CAMERA) }, kind = BtnKind.Primary)
                    }
                    cameraBroken -> NoticeBox(P.warn, "alert", "카메라를 열지 못했어요", "코드 직접 입력을 써 주세요.")
                    else -> Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(P.border)) {
                        QrCameraPreview(enabled = !busy && !scanHeld, onResult = { text ->
                            if (scanHeld) return@QrCameraPreview
                            scanHeld = true
                            try { submit(PairUri.parse(text)) } catch (e: IllegalArgumentException) {
                                error = "이 QR 은 ClipBridge 페어링 코드가 아니에요." to e.message
                            }
                        }, onCameraError = { cameraBroken = true }, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
                    }
                }
                Btn("코드 직접 입력", { manual = true; error = null }, icon = "type", modifier = Modifier.fillMaxWidth())
            } else {
                OutlinedTextField(hostField, { hostField = it.trim() }, singleLine = true, enabled = !busy,
                    label = { Text("맥 주소 (예: 100.x.y.z 또는 이름:8787)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(codeField, { codeField = it.uppercase().take(12) }, singleLine = true, enabled = !busy,
                    label = { Text("코드 8자리") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
                        keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth())
                Btn("페어링", {
                    try {
                        // 맥 주소 칸에 URI 전체를 붙여 넣어도 받는다
                        submit(if (hostField.startsWith("${PairUri.SCHEME}://")) PairUri.parse(hostField)
                               else PairUri.manual(hostField, codeField))
                    } catch (e: IllegalArgumentException) {
                        error = when (e.message) {
                            "bad host" -> "맥 주소는 Tailscale 주소(100.64~127 로 시작) 또는 MagicDNS 이름이어야 해요."
                            "bad code" -> "코드는 8자리예요. 0·O·1·I 는 쓰지 않아요."
                            "bad port" -> "포트 번호가 올바르지 않아요."
                            else -> "입력한 값을 다시 확인해 주세요."
                        } to e.message
                    }
                }, kind = BtnKind.Primary, busy = busy, modifier = Modifier.fillMaxWidth())
                if (cameraOk && !cameraBroken) Btn("QR 스캔으로", { manual = false; error = null }, icon = "camera",
                    modifier = Modifier.fillMaxWidth())
            }
            if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                Ic("loader", P.dim, 14.dp, spin = true); Spacer(Modifier.height(0.dp).padding(start = 6.dp))
                Text("맥에 확인하는 중…", fontSize = 13.sp, color = P.dim)
            }
            error?.let { (msg, raw) ->
                NoticeBox(P.danger, "circle-x", "페어링하지 못했어요", msg, raw = raw,
                    action = if (!manual && scanHeld) { { Btn("다시 읽기", { scanHeld = false; error = null }, icon = "refresh") } } else null)
            }
        }
    }
}
