package com.openpay.ledger

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.openpay.ledger.data.local.initDatabaseContext
import com.openpay.ledger.di.createAppComponent
import com.openpay.ledger.ui.OpenPayApp

class MainActivity : ComponentActivity() {
    private val component by lazy { createAppComponent() }

    override fun onCreate(savedInstanceState: Bundle?) {
        initDatabaseContext(applicationContext)
        super.onCreate(savedInstanceState)
        setContent { OpenPayApp(component.homeViewModel) }
    }

    override fun onDestroy() {
        component.homeViewModel.onCleared()
        super.onDestroy()
    }
}
