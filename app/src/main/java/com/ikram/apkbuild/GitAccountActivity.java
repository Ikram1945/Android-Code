package com.ikram.apkbuild;

import android.os.Bundle;
import android.widget.EditText;
import android.widget.Toast;

import com.ikram.apkbuild.git.GitAccount;

/**
 * Form akun Git: username + Personal Access Token GitHub (untuk push/pull)
 * dan identitas commit (nama + email). Token disimpan terenkripsi oleh
 * {@link GitAccount}; lihat kelas itu untuk catatan keamanannya.
 */
public class GitAccountActivity extends ThemedActivity {

    private EditText edtUsername, edtToken, edtName, edtEmail;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_git_account);

        edtUsername = findViewById(R.id.edtUsername);
        edtToken = findViewById(R.id.edtToken);
        edtName = findViewById(R.id.edtName);
        edtEmail = findViewById(R.id.edtEmail);

        GitAccount a = GitAccount.load(this);
        edtUsername.setText(a.username);
        edtToken.setText(a.token);
        edtName.setText(a.name);
        edtEmail.setText(a.email);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnSaveAccount).setOnClickListener(v -> {
            GitAccount out = new GitAccount();
            out.username = edtUsername.getText().toString();
            out.token = edtToken.getText().toString();
            out.name = edtName.getText().toString();
            out.email = edtEmail.getText().toString();
            try {
                out.save(this);
                Toast.makeText(this, "Akun Git disimpan", Toast.LENGTH_SHORT).show();
                finish();
            } catch (Exception e) {
                Toast.makeText(this, "Gagal menyimpan: " + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        });
    }
}
