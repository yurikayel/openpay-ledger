package com.openpay.ledger.web

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.CanvasBasedWindow
import com.openpay.ledger.di.createAppComponent
import com.openpay.ledger.ui.OpenPayApp

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val component = createAppComponent()
    CanvasBasedWindow(canvasElementId = "ComposeTarget", title = "OpenPay Ledger") {
        OpenPayApp(component.homeViewModel)
    }
}
