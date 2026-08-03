package com.openpay.ledger.desktop

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.openpay.ledger.di.createAppComponent
import com.openpay.ledger.ui.OpenPayApp

fun main() = application {
    val component = createAppComponent()
    Window(
        onCloseRequest = {
            component.homeViewModel.onCleared()
            exitApplication()
        },
        title = "OpenPay Ledger",
    ) {
        OpenPayApp(component.homeViewModel)
    }
}
