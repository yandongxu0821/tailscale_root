package cn.sharinghub.headscale.tailscale_root.core

import android.annotation.SuppressLint
import android.content.Context
import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.io.File
import java.io.FileOutputStream

object BinaryInstaller {

    private const val INSTALL_PATH = "/data/local/tailscale/"

    /**
     * 对外暴露给其他 root shell 应用使用的 CLI 入口。
     * 放在独立目录，避免和真实的 tailscale 二进制重名。
     */
    private const val CLI_PATH = "/data/local/bin/"
    private const val CLI_NAME = "tailscale"

    @SuppressLint("SetWorldReadable")
    private fun extractAndCopyBinary(context: Context, assetName: String, outputName: String): Boolean {
        return try {
            // 1. 写入到 app 私有目录
            val tempFile = File(context.filesDir, outputName)
            context.assets.open(assetName).use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output)
                }
            }
            tempFile.setReadable(true, false)
            tempFile.setExecutable(true, false)
            LogCollector.log("已写入临时文件: ${tempFile.absolutePath}")

            // 2. 使用 root 权限复制到目标目录
            val dstPath = INSTALL_PATH + outputName
            val copyCmd = "cp ${tempFile.absolutePath} $dstPath && chmod 755 $dstPath"
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", copyCmd))
            val code = process.waitFor()
            LogCollector.log("复制到 $dstPath 并赋权，返回码: $code")

            code == 0
        } catch (e: Exception) {
            LogCollector.log("安装 $assetName 失败: ${e.message}")
            false
        }
    }

    /**
     * 安装 CLI 入口脚本。
     *
     * 供其他拥有 root shell 的应用直接调用，例如：
     *   su -c "/data/local/bin/tailscale status"
     *   su -c "/data/local/bin/tailscale up --authkey=..."
     * 脚本会自动补上 --socket 参数，调用方无需关心 socket 路径。
     */
    @SuppressLint("SetWorldReadable")
    fun installCliWrapper(context: Context): Boolean {
        return try {
            val wrapper = File(context.filesDir, "tailscale_cli_wrapper")
            wrapper.writeText(
                "#!/system/bin/sh\n" +
                    "exec ${getTailscalePath()} --socket=${getTailscaleSockPath()} \"\$@\"\n"
            )
            wrapper.setReadable(true, false)
            wrapper.setExecutable(true, false)

            val dstPath = CLI_PATH + CLI_NAME
            val cmd = "mkdir -p $CLI_PATH && cp ${wrapper.absolutePath} $dstPath && chmod 755 $dstPath"
            val code = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
            LogCollector.log("安装 CLI 入口 $dstPath，返回码: $code")

            code == 0
        } catch (e: Exception) {
            LogCollector.log("安装 CLI 入口失败: ${e.message}")
            false
        }
    }

    fun installAllBinaries(context: Context): Boolean {
        return try {
            // 创建目标目录
            val mkdirCmd = "mkdir -p $INSTALL_PATH && chmod 755 $INSTALL_PATH"
            val result = Runtime.getRuntime().exec(arrayOf("su", "-c", mkdirCmd)).waitFor()
            LogCollector.log("创建安装目录 $INSTALL_PATH 返回码: $result")

            val ok1 = extractAndCopyBinary(context, "tailscaled", "tailscaled")
            val ok2 = extractAndCopyBinary(context, "tailscale", "tailscale")
            val ok3 = installCliWrapper(context)

            if (ok1 && ok2 && ok3) {
                LogCollector.log("CLI 已就绪：${getCliPath()}（root shell 可直接调用，无需 --socket）")
            }

            ok1 && ok2 && ok3
        } catch (e: Exception) {
            LogCollector.log("安装失败: ${e.message}")
            false
        }
    }

    fun getTailscaledPath(): String = INSTALL_PATH + "tailscaled"
    fun getTailscalePath(): String = INSTALL_PATH + "tailscale"
    fun getTailscaleSockPath(): String = INSTALL_PATH + "tailscaled.sock"

    /** 其他 root shell 应用应使用的 CLI 入口路径。 */
    fun getCliPath(): String = CLI_PATH + CLI_NAME
    // fun getInstallPath(): String = INSTALL_PATH
}
