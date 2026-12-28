package com.tele2drive.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tele2drive.app.ui.AppRoot
import com.tele2drive.app.ui.T2DTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            T2DTheme {
                AppRoot(viewModel())
            }
        }
    }
}
