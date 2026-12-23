package com.example.layarotgmirror

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<View>(R.id.cardReceiver).setOnClickListener {
            startActivity(Intent(this, ReceiverActivity::class.java))
        }

        findViewById<View>(R.id.cardSender).setOnClickListener {
            startActivity(Intent(this, SenderActivity::class.java))
        }
    }
}
