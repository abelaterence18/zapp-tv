package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import com.zapptv.R
import com.zapptv.data.Repo
import kotlinx.coroutines.launch

class SplashActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        lifecycleScope.launch {
            val p = Repo.active()
            if (p == null) startActivity(Intent(this@SplashActivity, AddPlaylistActivity::class.java).putExtra("first", true))
            else startActivity(Intent(this@SplashActivity, HomeActivity::class.java).putExtra("resumeLive", true))
            finish()
        }
    }
}
