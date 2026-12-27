package cn.sharinghub.headscale.tailscale_root.core

import cn.sharinghub.headscale.tailscale_root.util.LogCollector
import java.io.File

/**
 * 二进制文件管理：路径约定、安装状态检查、暂存/备份/原子替换/回滚。
 *
 * 包内不再携带二进制，实际下载与版本判断由 [UpdateManager] 负责。
 * 暂存目录与安装目录位于同一文件系统，保证 `mv` 为原子 rename。
 */
object BinaryInstaller {

    private const val INSTALL_PATH = "/data/local/tailscale/"
    private const val STAGING_PATH = "/data/local/tailscale/.staging/"
    private const val BACKUP_PATH = "/data/local/tailscale/backup/"

    fun getTailscaledPath(): String = INSTALL_PATH + "tailscaled"
    fun getTailscalePath(): String = INSTALL_PATH + "tailscale"
    fun getTailscaleSockPath(): String = INSTALL_PATH + "tailscaled.sock"

    private fun stagingTailscalePath(): String = STAGING_PATH + "tailscale"
    private fun stagingTailscaledPath(): String = STAGING_PATH + "tailscaled"
    private fun backupTailscalePath(): String = BACKUP_PATH + "tailscale"
    private fun backupTailscaledPath(): String = BACKUP_PATH + "tailscaled"

    /** 两个二进制是否都已安装且可执行。 */
    fun isInstalled(): Boolean {
        val res = RootShell.exec(
            "[ -x ${getTailscalePath()} ] && [ -x ${getTailscaledPath()} ] && echo OK"
        )
        return res.output.contains("OK")
    }

    /** 将解压出的新二进制复制到暂存目录并设置权限。 */
    fun stageBinaries(tailscaleSrc: File, tailscaledSrc: File): Boolean {
        val stagedTailscale = stagingTailscalePath()
        val stagedTailscaled = stagingTailscaledPath()
        val cmds = listOf(
            "mkdir -p $INSTALL_PATH $STAGING_PATH && chmod 755 $INSTALL_PATH $STAGING_PATH",
            "cp '${tailscaleSrc.absolutePath}' $stagedTailscale && chmod 755 $stagedTailscale",
            "cp '${tailscaledSrc.absolutePath}' $stagedTailscaled && chmod 755 $stagedTailscaled",
            "[ -x $stagedTailscale ] && [ -x $stagedTailscaled ] && echo STAGED"
        )
        val res = RootShell.exec(cmds)
        val ok = res.output.contains("STAGED")
        if (!ok) LogCollector.log("暂存新二进制失败：${res.output.ifBlank { res.error }}")
        return ok
    }

    /** 备份当前已安装的两个二进制，供替换失败时回滚。 */
    fun backupExisting(): Boolean {
        val cmds = listOf(
            "mkdir -p $BACKUP_PATH && chmod 755 $BACKUP_PATH",
            "cp -p ${getTailscalePath()} ${backupTailscalePath()}",
            "cp -p ${getTailscaledPath()} ${backupTailscaledPath()}",
            "[ -f ${backupTailscalePath()} ] && [ -f ${backupTailscaledPath()} ] && echo BACKED_UP"
        )
        val res = RootShell.exec(cmds)
        val ok = res.output.contains("BACKED_UP")
        if (!ok) LogCollector.log("备份旧二进制失败：${res.output.ifBlank { res.error }}")
        return ok
    }

    /** 保持安装目录 0755、二进制 0755，便于其他应用遍历目录并调用 tailscale CLI。 */
    fun ensurePermissions() {
        RootShell.exec(
            "mkdir -p $INSTALL_PATH; " +
                "chmod 0755 $INSTALL_PATH; " +
                "chmod 0755 ${getTailscalePath()} ${getTailscaledPath()} 2>/dev/null; " +
                "stat -c '%a %n' $INSTALL_PATH 2>/dev/null || true"
        )
    }

    /** 用暂存目录中的新二进制原子替换正式文件（同分区 mv rename）。 */
    fun commitStaged(): Boolean {
        val cmds = listOf(
            "mv -f ${stagingTailscalePath()} ${getTailscalePath()}",
            "mv -f ${stagingTailscaledPath()} ${getTailscaledPath()}",
            "chmod 0755 $INSTALL_PATH",
            "chmod 0755 ${getTailscalePath()} ${getTailscaledPath()}",
            "[ -x ${getTailscalePath()} ] && [ -x ${getTailscaledPath()} ] && echo COMMITTED"
        )
        val res = RootShell.exec(cmds)
        val ok = res.output.contains("COMMITTED")
        if (!ok) LogCollector.log("替换二进制失败：${res.output.ifBlank { res.error }}")
        return ok
    }

    /** 从备份恢复旧二进制（同样通过暂存目录原子替换，并保留备份文件）。 */
    fun rollbackFromBackup(): Boolean {
        val stagedTailscale = stagingTailscalePath()
        val stagedTailscaled = stagingTailscaledPath()
        val cmds = listOf(
            "mkdir -p $STAGING_PATH",
            "cp -p ${backupTailscalePath()} $stagedTailscale && cp -p ${backupTailscaledPath()} $stagedTailscaled",
            "mv -f $stagedTailscale ${getTailscalePath()}",
            "mv -f $stagedTailscaled ${getTailscaledPath()}",
            "chmod 0755 $INSTALL_PATH",
            "chmod 0755 ${getTailscalePath()} ${getTailscaledPath()}",
            "[ -x ${getTailscalePath()} ] && [ -x ${getTailscaledPath()} ] && echo ROLLED_BACK"
        )
        val res = RootShell.exec(cmds)
        val ok = res.output.contains("ROLLED_BACK")
        if (!ok) LogCollector.log("回滚旧二进制失败：${res.output.ifBlank { res.error }}")
        return ok
    }

    /** 首次安装失败时清理已落盘的残缺二进制。 */
    fun removeInstalled() {
        RootShell.exec("rm -f ${getTailscalePath()} ${getTailscaledPath()}")
    }

    /** 清理暂存目录。 */
    fun cleanupStaging() {
        RootShell.exec("rm -rf $STAGING_PATH")
    }

    /** 删除整个部署目录：二进制、暂存、备份、状态与日志。 */
    fun removeAll(): Boolean {
        val res = RootShell.exec(
            listOf(
                "rm -rf $INSTALL_PATH",
                "[ ! -e $INSTALL_PATH ] && echo REMOVED",
            )
        )
        return res.output.contains("REMOVED")
    }
}
