package io.github.fifary

import android.os.Bundle
import android.widget.Toast
import io.github.fifary.ui.S
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.activity.enableEdgeToEdge
import io.github.fifary.data.NotesStore
import io.github.fifary.data.SettingsStore
import io.github.fifary.data.Vault

// FragmentActivity：BiometricPrompt 只收这个当宿主
class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        SettingsStore.load(this)
        check(Vault.selfCheck()) { "vault 读写自检失败" }
        setContent { FifaryApp() }
    }

    override fun onStart() {
        super.onStart()
        if (!NotesStore.load(this)) {
            Toast.makeText(this, S("笔记目录不可用，请检查存储权限后重试"), Toast.LENGTH_LONG).show()
        }
    }
}
