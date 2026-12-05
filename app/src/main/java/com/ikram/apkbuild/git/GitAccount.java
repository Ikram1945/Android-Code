package com.ikram.apkbuild.git;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Akun Git untuk remote: username + token GitHub dan identitas commit.
 *
 * Meniru pola FileAccountStore-nya CodeAssist: metadata (username, nama,
 * email) disimpan polos di SharedPreferences privat aplikasi, sedangkan
 * token disimpan terenkripsi AES-GCM. Kunci enkripsi dibuat acak sekali
 * dan disimpan di file terpisah di penyimpanan privat aplikasi, jadi
 * token tidak pernah menempel pada folder proyek di /sdcard.
 *
 * Catatan jujur (sama seperti dokumentasi CodeAssist): ini melindungi
 * file, bukan proses — batas pemisah antar-aplikasi dari Android-lah
 * yang sebenarnya menjaga token ini.
 */
public class GitAccount {
    private static final String PREFS = "git_account";
    private static final String KEY_FILE = "git_key";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;

    public String username = "";
    public String token = "";
    public String name = "";
    public String email = "";

    public static GitAccount load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        GitAccount a = new GitAccount();
        a.username = p.getString("username", "");
        a.name = p.getString("name", "");
        a.email = p.getString("email", "");
        String enc = p.getString("token_enc", "");
        if (enc != null && !enc.isEmpty()) {
            try {
                a.token = decrypt(ctx, enc);
            } catch (Exception e) {
                a.token = "";
            }
        }
        return a;
    }

    public void save(Context ctx) throws Exception {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("username", username == null ? "" : username.trim())
                .putString("name", name == null ? "" : name.trim())
                .putString("email", email == null ? "" : email.trim())
                .putString("token_enc", token == null || token.trim().isEmpty()
                        ? "" : encrypt(ctx, token.trim()))
                .apply();
    }

    public boolean hasToken() {
        return token != null && !token.trim().isEmpty();
    }

    // ---- AES-GCM ------------------------------------------------------------

    private static SecretKeySpec key(Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), KEY_FILE);
        byte[] raw;
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                String b64 = new String(readAll(in), StandardCharsets.UTF_8).trim();
                raw = Base64.decode(b64, Base64.NO_WRAP);
            }
        } else {
            raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(Base64.encode(raw, Base64.NO_WRAP));
            }
        }
        return new SecretKeySpec(raw, "AES");
    }

    private static String encrypt(Context ctx, String plain) throws Exception {
        byte[] iv = new byte[GCM_IV_BYTES];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key(ctx), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String decrypt(Context ctx, String b64) throws Exception {
        byte[] all = Base64.decode(b64, Base64.NO_WRAP);
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(all, 0, iv, 0, GCM_IV_BYTES);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(ctx), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] pt = c.doFinal(all, GCM_IV_BYTES, all.length - GCM_IV_BYTES);
        return new String(pt, StandardCharsets.UTF_8);
    }

    private static byte[] readAll(FileInputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[256];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
