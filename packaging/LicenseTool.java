import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;

/**
 * 授权签发工具（M5-P6，随发行版交付给发行方，不参与运行）。
 *
 * JDK 21 单文件运行，不需要任何第三方库：
 *
 * <pre>
 *   java packaging/LicenseTool.java keygen  --out keys
 *   java packaging/LicenseTool.java issue   --key keys/private.key \
 *        --fingerprint 3F2A... --licensee "某某公司" --days 365
 * </pre>
 *
 * keygen 产出：
 *   private.key  PKCS#8(Base64)，离线保存，**不要**发给客户
 *   public.key   32 字节裸公钥(Base64)，配到后端 AIDA_LICENSE_PUBLIC_KEY
 *
 * issue 产出：AIDA1.&lt;payloadBase64Url&gt;.&lt;signatureBase64Url&gt;，整串发给客户粘贴激活。
 *
 * 签名对象是 payload 的 Base64Url 文本（不是 JSON 字节），与
 * FileLicenseService.verify 保持一致——两端只要有一处换算法就全部失效，
 * 所以这里刻意不做"更优雅"的 JSON 规范化。
 */
public final class LicenseTool {

    private static final String SPKI_PREFIX = "302a300506032b6570032100";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            return;
        }
        String command = args[0];
        Args parsed = Args.parse(args);
        switch (command) {
            case "keygen" -> keygen(parsed.required("out"));
            case "issue" -> issue(parsed);
            default -> usage();
        }
    }

    private static void usage() {
        System.out.println("""
                用法：
                  java LicenseTool.java keygen --out <目录>
                  java LicenseTool.java issue  --key <私钥文件> --fingerprint <硬件指纹>
                                               [--licensee <名称>] [--days 365] [--features pro]
                """);
    }

    private static void keygen(String outDir) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        KeyPair pair = generator.generateKeyPair();
        Path dir = Path.of(outDir);
        Files.createDirectories(dir);
        String privateKey = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
        String publicKey = Base64.getEncoder().encodeToString(rawPublicKey(pair));
        Files.writeString(dir.resolve("private.key"), privateKey, StandardCharsets.US_ASCII);
        Files.writeString(dir.resolve("public.key"), publicKey, StandardCharsets.US_ASCII);
        System.out.println("私钥：" + dir.resolve("private.key"));
        System.out.println("公钥（配到 AIDA_LICENSE_PUBLIC_KEY）：" + publicKey);
    }

    private static void issue(Args args) throws Exception {
        Path keyFile = Path.of(args.required("key"));
        String fingerprint = args.required("fingerprint");
        String licensee = args.get("licensee", "");
        String features = args.get("features", "");

        byte[] pkcs8 = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.US_ASCII).trim());
        PrivateKey privateKey = KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(pkcs8));

        Instant now = Instant.now();
        String expiresArg = args.get("expires", "");
        Instant expires;
        if (!expiresArg.isBlank()) {
            expires = Instant.parse(expiresArg);
        } else {
            int days = Integer.parseInt(args.get("days", "365"));
            expires = days <= 0 ? null : now.plus(days, ChronoUnit.DAYS);
        }
        String payload = payloadJson(fingerprint, licensee, now, expires, features);
        String payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(payloadB64.getBytes(StandardCharsets.US_ASCII));
        String signature = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());

        System.out.println("AIDA1." + payloadB64 + "." + signature);
    }

    private static String payloadJson(String fingerprint, String licensee, Instant issuedAt,
                                      Instant expiresAt, String features) {
        StringBuilder json = new StringBuilder("{");
        json.append("\"v\":1");
        json.append(",\"fingerprint\":\"").append(escape(fingerprint)).append('"');
        json.append(",\"licensee\":\"").append(escape(licensee)).append('"');
        json.append(",\"issuedAt\":\"").append(issuedAt.toString()).append('"');
        if (expiresAt != null) {
            json.append(",\"expiresAt\":\"").append(expiresAt.toString()).append('"');
        }
        json.append(",\"features\":[");
        boolean first = true;
        for (String feature : features.split(",")) {
            if (feature.isBlank()) {
                continue;
            }
            if (!first) {
                json.append(',');
            }
            json.append('"').append(escape(feature.trim())).append('"');
            first = false;
        }
        json.append("]}");
        return json.toString();
    }

    /** 从 SPKI 里截出 32 字节裸公钥（后端只认裸公钥，避免带 DER 头）。 */
    private static byte[] rawPublicKey(KeyPair pair) {
        byte[] encoded = pair.getPublic().getEncoded();
        byte[] prefix = java.util.HexFormat.of().parseHex(SPKI_PREFIX);
        if (encoded.length == prefix.length + 32) {
            byte[] raw = new byte[32];
            System.arraycopy(encoded, prefix.length, raw, 0, 32);
            return raw;
        }
        return encoded;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static final class Args {
        private final java.util.Map<String, String> values = new java.util.HashMap<>();

        static Args parse(String[] args) {
            Args parsed = new Args();
            for (int i = 1; i < args.length - 1; i++) {
                if (args[i].startsWith("--")) {
                    parsed.values.put(args[i].substring(2), args[i + 1]);
                    i++;
                }
            }
            return parsed;
        }

        String get(String key, String fallback) {
            return values.getOrDefault(key, fallback);
        }

        String required(String key) {
            String value = values.get(key);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("缺少参数 --" + key);
            }
            return value;
        }
    }
}
