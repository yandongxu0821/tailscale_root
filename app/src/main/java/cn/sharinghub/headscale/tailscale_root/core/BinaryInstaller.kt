package cn.sharinghub.headscale.tailscale_root.core

import android.annotation.SuppressLint
import android.content.Context
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.io.File
import java.io.FileOutputStream

object BinaryInstaller {

    private const val INSTALL_PATH = "/data/local/tailscale/"

    @SuppressLint("SetWorldReadable")
    private fun extractToTemp(context: Context, assetName: String, outputName: String): File {
        val tempFile = File(context.filesDir, outputName)
        context.assets.open(assetName).use { input ->
            FileOutputStream(tempFile).use { output ->
                input.copyTo(output)
            }
        }
        tempFile.setReadable(true, false)
        tempFile.setExecutable(true, false)
        return tempFile
    }

    /**
     * 一次性安装 tailscaled / tailscale 二进制。
     *
     * 整个流程合并到 **单次 RootShell.exec**（最终走 PersistentSu 管道），
     * 避免以前 mkdir / cp tailscaled / cp tailscale 分别多次
     * Runtime.exec("su", "-c", ...) 每次都产生一次 SuperSU NativeAccess 泄漏。
     */
    @SuppressLint("SetWorldReadable")
    fun installAllBinaries(context: Context): Boolean {
        return try {
            // 1. 先把两个资产写到 App 私有目录（不走 root）
            val tempTailscaled = extractToTemp(context, "tailscaled", "tailscaled")
            val tempTailscale = extractToTemp(context, "tailscale", "tailscale")
            LogCollector.log("资产已写入临时目录")

            // 2. 一次 PersistentSu 调用完成 mkdir + cp + chmod（只 fork 一次 su）
            val cmds = listOf(
                // 安装目录
                "mkdir -p $INSTALL_PATH && chmod 755 $INSTALL_PATH",
                // tailscaled 二进制
                "cp ${tempTailscaled.absolutePath} ${getTailscaledPath()} && chmod 755 ${getTailscaledPath()}",
                // tailscale CLI
                "cp ${tempTailscale.absolutePath} ${getTailscalePath()} && chmod 755 ${getTailscalePath()}"
            )
            val result = RootShell.exec(cmds)

            LogCollector.log("二进制安装: success=${result.success}")
            if (!result.success) {
                LogCollector.log("⚠ 安装失败输出: ${result.output.ifBlank { result.error }}")
                return false
            }

            true
        } catch (e: Exception) {
            LogCollector.log("安装失败: ${e.message}")
            false
        }
    }

    fun getTailscaledPath(): String = INSTALL_PATH + "tailscaled"
    fun getTailscalePath(): String = INSTALL_PATH + "tailscale"
    fun getTailscaleSockPath(): String = INSTALL_PATH + "tailscaled.sock"
}
