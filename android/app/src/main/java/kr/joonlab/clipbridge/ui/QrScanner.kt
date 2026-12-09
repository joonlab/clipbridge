package kr.joonlab.clipbridge.ui

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kr.joonlab.clipbridge.PairUri
import kr.joonlab.clipbridge.ui.qr.QrDecode
import java.util.concurrent.Executors

/**
 * 뒷면 카메라 미리보기 + QR 읽기. clipbridge:// 로 시작하는 값만 넘긴다.
 * 프레임은 기기 안에서만 읽고 저장하지 않는다. 구조는 Unison(MIT) 의 QrCameraPreview 를 참고했다.
 */
@Composable
internal fun QrCameraPreview(enabled: Boolean, onResult: (String) -> Unit, onCameraError: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnResult by rememberUpdatedState(onResult)
    val providerFuture = remember { ProcessCameraProvider.getInstance(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    var disposed by remember { mutableStateOf(false) }
    var analysisUseCase by remember { mutableStateOf<ImageAnalysis?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            disposed = true
            analysisUseCase?.clearAnalyzer()
            runCatching { if (providerFuture.isDone) providerFuture.get().unbindAll() }
            executor.shutdown()
        }
    }
    AndroidView(modifier = modifier, factory = { viewContext ->
        val previewView = PreviewView(viewContext)
        providerFuture.addListener({
            if (disposed) return@addListener
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { proxy ->
                    proxy.use {
                        if (!currentEnabled) return@setAnalyzer
                        // Y 평면이 밝기다. ZXing 이 그대로 읽고, QR 은 회전과 무관하게 읽힌다.
                        val y = proxy.planes[0]
                        val bytes = ByteArray(y.buffer.remaining()).also { y.buffer.get(it) }
                        QrDecode.decode(bytes, proxy.width, proxy.height, y.rowStride)
                            ?.takeIf { it.startsWith("${PairUri.SCHEME}://") }
                            ?.let { code -> mainExecutor.execute { currentOnResult(code) } }
                    }
                }
                provider.unbindAll()
                analysisUseCase = analysis
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                if (!disposed) onCameraError()
            }
        }, ContextCompat.getMainExecutor(viewContext))
        previewView
    })
}
