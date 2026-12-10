package com.aida.license;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 硬件指纹（M5-P6）。
 *
 * <p>取"装机后稳定、重装系统才变"的两项：Windows {@code MachineGuid} + 计算机名。
 * 不取 MAC / 磁盘序列号：换网卡、插拔硬盘都会让授权失效，而这两项不会。</p>
 *
 * <p>结果做 SHA-256 后取前 32 位十六进制：授权码里不需要出现原始 GUID
 * （那等于把机器标识发到邮件里）。</p>
 */
public final class HardwareFingerprint {

    private static final Logger log = LoggerFactory.getLogger(HardwareFingerprint.class);

    private static volatile String cached;

    private HardwareFingerprint() {
    }

    public static String current() {
        String value = cached;
        if (value != null) {
            return value;
        }
        synchronized (HardwareFingerprint.class) {
            if (cached == null) {
                cached = compute();
            }
            return cached;
        }
    }

    private static String compute() {
        String mode = System.getProperty("aida.fingerprint.mode",
                System.getenv().getOrDefault("AIDA_FINGERPRINT_MODE", "auto"));
        // 受限环境里 reg 可能被安全软件禁用：显式配 mac 就跳过注册表，避免每次启动都报一次错
        String machineGuid = "mac".equalsIgnoreCase(mode) ? "usemac" : readMachineGuid();
        String computer = System.getenv().getOrDefault("COMPUTERNAME", "unknown-host");
        String seed;
        if (machineGuid.startsWith("unavailable") || machineGuid.startsWith("not-found")
                || machineGuid.startsWith("timeout")) {
            // 读不到注册表时退到物理网卡 MAC（排序后取摘要）：换网卡会变，
            // 但比"只有主机名"稳定得多；企业批量部署更推荐用注册表路径
            seed = macAddresses() + "|" + computer.toUpperCase(Locale.ROOT);
            log.info("硬件指纹使用网卡回退方案（MachineGuid 不可用）");
        } else {
            seed = machineGuid + "|" + computer.toUpperCase(Locale.ROOT);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32).toUpperCase(Locale.ROOT);
        } catch (Exception ex) {
            log.warn("计算硬件指纹失败，退化为计算机名：{}", ex.toString());
            return Integer.toHexString(seed.hashCode()).toUpperCase(Locale.ROOT);
        }
    }

    /** 物理网卡 MAC（排除回环/虚拟网卡），排序后拼成一串。 */
    private static String macAddresses() {
        try {
            return NetworkInterface.networkInterfaces()
                    .filter(nic -> {
                        try {
                            String name = (nic.getName() + " " + nic.getDisplayName()).toLowerCase(Locale.ROOT);
                            return nic.isUp() && !nic.isLoopback() && nic.getHardwareAddress() != null
                                    && !name.contains("virtual") && !name.contains("vmware")
                                    && !name.contains("vbox") && !name.contains("hyper-v")
                                    && !name.contains("tailscale") && !name.contains("vethernet");
                        } catch (Exception ex) {
                            return false;
                        }
                    })
                    .map(nic -> {
                        try {
                            return HexFormat.of().formatHex(nic.getHardwareAddress());
                        } catch (Exception ex) {
                            return "";
                        }
                    })
                    .filter(mac -> !mac.isEmpty())
                    .sorted()
                    .reduce("", (a, b) -> a + b);
        } catch (Exception ex) {
            return "no-mac";
        }
    }

    /**
     * 读 {@code HKLM\SOFTWARE\Microsoft\Cryptography\MachineGuid}。
     * 用 {@code reg query} 而不是 JNI：只读一次、结果缓存，进程开销可忽略。
     */
    private static String readMachineGuid() {
        Process process = null;
        try {
            process = new ProcessBuilder("reg", "query", "HKLM\\SOFTWARE\\Microsoft\\Cryptography", "/v", "MachineGuid")
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "timeout";
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    int idx = trimmed.indexOf("REG_SZ");
                    if (idx >= 0) {
                        return trimmed.substring(idx + "REG_SZ".length()).trim();
                    }
                }
            }
            return "not-found";
        } catch (Exception ex) {
            log.warn("读取 MachineGuid 失败（指纹将只含计算机名）：{}", ex.toString());
            return "unavailable";
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
