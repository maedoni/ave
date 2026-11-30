package com.maedoni.ave

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.maedoni.ave.ui.AveApp
import com.maedoni.ave.ui.AveTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AveTheme {
                AveApp()
            }
        }
    }
}
