package com.chainline.connector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class JwtSigner {
    private JwtSigner() {}

    static String sign(ObjectMapper mapper, String algorithm, String issuer, String subject, String audience, long expiresIn, String signingKey, String privateKey)
            throws Exception {
        String alg = algorithm == null || algorithm.isBlank() ? "HS256" : algorithm.toUpperCase(Locale.ROOT);
        ObjectNode header = mapper.createObjectNode();
        header.put("alg", alg);
        header.put("typ", "JWT");
        long now = Instant.now().getEpochSecond();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("iss", issuer);
        payload.put("sub", subject);
        payload.put("aud", audience);
        payload.put("iat", now);
        payload.put("exp", now + Math.max(30, expiresIn));
        String signingInput = base64Url(mapper.writeValueAsBytes(header)) + "." + base64Url(mapper.writeValueAsBytes(payload));
        byte[] signature = switch (alg) {
            case "HS256" -> hmac(signingKey, signingInput);
            case "RS256" -> rsa(privateKey, signingInput);
            default -> throw new IllegalArgumentException("Unsupported JWT algorithm: " + alg);
        };
        return signingInput + "." + base64Url(signature);
    }

    private static byte[] hmac(String secret, String signingInput) throws Exception {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("JWT HS256 requires signingKey or clientSecret");
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] rsa(String pem, String signingInput) throws Exception {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("JWT RS256 requires privateKey");
        }
        String normalized = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(normalized)));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signature.sign();
    }

    private static String base64Url(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
