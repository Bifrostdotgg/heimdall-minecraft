package com.heimdall.core.feed;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The public keys a feed may be signed with, by key id.
 *
 * <p>Compiled in on purpose: whoever controls the feed's DNS or hosting must not be able to
 * message every admin in the fleet, so trust cannot come from anywhere the feed itself is served.
 * A new key therefore means a plugin release. Keep the old key here for a release or two after a
 * rotation so servers that have not updated keep verifying.
 *
 * <p>Each value is a base64 X.509 SubjectPublicKeyInfo of an ECDSA P-256 key, as the license
 * system's {@code scripts/plugin-feed-keygen.ts} prints it. ECDSA rather than Ed25519 because the
 * core targets Java 8, and Ed25519 arrived in Java 15.
 *
 * <p>Empty until the first key is generated: with no key, every feed is refused and the plugin
 * behaves as if there were none.
 */
public final class FeedKeys {

    private static final Map<String, String> OFFICIAL;

    static {
        Map<String, String> keys = new LinkedHashMap<String, String>();
        // keys.put("<keyId>", "<base64 SPKI>");
        OFFICIAL = Collections.unmodifiableMap(keys);
    }

    private FeedKeys() {
    }

    /** The compiled-in keys, decoded. A key that does not decode is left out. */
    public static Map<String, PublicKey> official() {
        return decode(OFFICIAL);
    }

    /** How many keys are compiled in; a test checks every one of them decodes. */
    static int compiledCount() {
        return OFFICIAL.size();
    }

    /** Decodes base64 SPKI keys; used by {@link #official()} and by tests. */
    public static Map<String, PublicKey> decode(Map<String, String> encoded) {
        Map<String, PublicKey> out = new LinkedHashMap<String, PublicKey>();
        for (Map.Entry<String, String> entry : encoded.entrySet()) {
            try {
                byte[] der = Base64.getDecoder().decode(entry.getValue().trim());
                out.put(entry.getKey(), KeyFactory.getInstance("EC")
                        .generatePublic(new X509EncodedKeySpec(der)));
            } catch (Exception unusable) {
                // A malformed constant is a build mistake; a test covers the shipped set.
            }
        }
        return Collections.unmodifiableMap(out);
    }
}
