package com.heimdall.core.feed;

import com.heimdall.core.json.Payload;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;

/**
 * Opens the signed envelope the feed is served in.
 *
 * <pre>
 *   { "format": "heimdall-plugin-feed", "keyId": "...",
 *     "payload": base64(UTF-8 JSON), "signature": base64(DER ECDSA P-256 / SHA-256 over the bytes) }
 * </pre>
 *
 * <p>The signature covers the payload's bytes exactly as sent, so neither side ever has to agree on
 * a canonical JSON form. The other half is {@code license-system/lib/plugin-feed-signing.ts} in the
 * Heimdall repo.
 */
public final class SignedFeed {

    public static final String FORMAT = "heimdall-plugin-feed";
    /** The largest envelope accepted; the server refuses to publish a larger one. */
    public static final int MAX_BYTES = 64 * 1024;

    private SignedFeed() {
    }

    /**
     * The verified payload text.
     *
     * @throws FeedRejectedException when the envelope is malformed, names a key this build does
     *     not have, or its signature does not verify
     */
    public static String open(String envelopeText, Map<String, PublicKey> keys)
            throws FeedRejectedException {
        if (envelopeText == null || envelopeText.length() > MAX_BYTES) {
            throw new FeedRejectedException("the feed is empty or too large");
        }
        Payload envelope = Payload.parse(envelopeText);
        if (!FORMAT.equals(envelope.string("format", ""))) {
            throw new FeedRejectedException("not a Heimdall plugin feed");
        }
        String keyId = envelope.string("keyId", "");
        PublicKey key = keys.get(keyId);
        if (key == null) {
            throw new FeedRejectedException("signed with key '" + keyId + "', which this build does not trust");
        }
        byte[] payload;
        byte[] signature;
        try {
            payload = Base64.getDecoder().decode(envelope.string("payload", ""));
            signature = Base64.getDecoder().decode(envelope.string("signature", ""));
        } catch (IllegalArgumentException badBase64) {
            throw new FeedRejectedException("the feed is not valid base64");
        }
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(payload);
            if (!verifier.verify(signature)) {
                throw new FeedRejectedException("the signature does not verify");
            }
        } catch (GeneralSecurityException | RuntimeException broken) {
            // A malformed DER signature throws SignatureException rather than answering false.
            throw new FeedRejectedException("the signature does not verify");
        }
        return new String(payload, StandardCharsets.UTF_8);
    }
}
