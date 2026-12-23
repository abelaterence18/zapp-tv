package com.zapptv.epg;

import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Zapp Cloud Code: 10 numbers that stand for the long Zapp Cloud Guide key.
 *
 * The repository holds one small file per code (codes/). Its name and its lock are both worked out from the 10 numbers
 * with a deliberately slow calculation, so neither the code nor the key can be read from it. A box works out the name,
 * fetches the file, unlocks it and from then on uses the long key exactly as if it had been typed in.
 */
public final class CodeBox {
    public static final int DIGITS = 10;
    static final int ROUNDS = 150_000;
    private CodeBox() {}

    /** "482 173 9056" / "482-173-9056" -> "4821739056"; "" when it is not a number code */
    public static String clean(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '-' || c == '.' || c == '\u00a0') continue;
            int d = Character.digit(c, 10);
            if (d < 0) return "";
            b.append((char) ('0' + d));
        }
        return b.length() == DIGITS ? b.toString() : "";
    }

    /** the file's name and the key that opens it (takes a moment, on purpose) */
    public static final class Opened { public final String name; final byte[] key; Opened(String n, byte[] k) { name = n; key = k; } }

    public static Opened derive(String code) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(code.toCharArray(), "zapp-cloud-code-v1".getBytes("UTF-8"), ROUNDS, 160);
        // SHA1 variant: the only one every Android version has
        byte[] dk = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).getEncoded();
        return new Opened(hex(sha("zapp-code-name-v1|", dk)).substring(0, 32), sha("zapp-code-key-v1|", dk));
    }

    /** the long key inside the file; throws when the file is damaged or belongs to another code */
    public static String open(Opened o, String file) throws Exception {
        byte[] all = unhex(file.trim());
        if (all.length < 29) throw new IllegalArgumentException("code file");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(o.key, "AES"), new GCMParameterSpec(128, all, 0, 12));
        c.updateAAD(o.name.getBytes("UTF-8"));
        return new String(c.doFinal(all, 12, all.length - 12), "UTF-8");
    }

    private static byte[] sha(String tag, byte[] b) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        d.update(tag.getBytes("UTF-8"));
        return d.digest(b);
    }
    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) { s.append(Character.forDigit((x >> 4) & 15, 16)); s.append(Character.forDigit(x & 15, 16)); }
        return s.toString();
    }
    private static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4) | Character.digit(s.charAt(2 * i + 1), 16));
        return b;
    }
}
