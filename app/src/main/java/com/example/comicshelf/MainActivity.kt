package com.example.comicshelf

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

class MainActivity : ComponentActivity() {
    private var folderCallback: ((Uri?) -> Unit)? = null

    // 让系统文件夹选择器直接打开内部存储根目录（列出所有文件夹），而不是「最近 / Recent」。
    private val initialFolderUri: Uri? = runCatching {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:")
    }.getOrNull()

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            // 只申请读权限；部分文件管理器的持久化授权会失败，失败时应用本次仍可使用。
            val persisted = runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            if (!persisted) {
                Toast.makeText(this, "无法长期保存文件夹权限，重启应用后可能需要重新选择。", Toast.LENGTH_LONG).show()
            }
        }
        val callback = folderCallback
        folderCallback = null
        callback?.invoke(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 边到边绘制：漫画书架的木隔板可以一直铺到导航栏下方，不再出现白色系统条。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.Transparent.toArgb()
        window.navigationBarColor = Color.Transparent.toArgb()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContent {
            // 书架和详情页统一使用纯白背景。
            MaterialTheme(
                colorScheme = lightColorScheme(
                    background = Color.White,
                    surface = Color.White,
                    surfaceContainer = Color.White,
                    surfaceContainerHigh = Color.White,
                    surfaceContainerHighest = Color.White,
                    surfaceContainerLow = Color.White,
                    surfaceContainerLowest = Color.White
                ),
                // 所有圆角元素统一改成直角。
                shapes = Shapes(
                    extraSmall = RoundedCornerShape(0.dp),
                    small = RoundedCornerShape(0.dp),
                    medium = RoundedCornerShape(0.dp),
                    large = RoundedCornerShape(0.dp),
                    extraLarge = RoundedCornerShape(0.dp)
                )
            ) {
                Surface(Modifier.fillMaxSize(), color = Color.White) {
                    ComicShelfApp { callback ->
                        folderCallback = callback
                        folderPicker.launch(initialFolderUri)
                    }
                }
            }
        }
    }
}
