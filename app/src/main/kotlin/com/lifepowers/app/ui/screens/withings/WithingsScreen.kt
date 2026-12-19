package com.lifepowers.app.ui.screens.withings

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifepowers.app.connectors.WithingsMapper
import com.lifepowers.app.ui.components.BodyLine
import com.lifepowers.app.ui.components.CardTitle
import com.lifepowers.app.ui.components.CloudPresets
import com.lifepowers.app.ui.components.Clouds
import com.lifepowers.app.ui.components.InkButton
import com.lifepowers.app.ui.components.MutedLine
import com.lifepowers.app.ui.components.PrimaryButton
import com.lifepowers.app.ui.components.ScreenHeader
import com.lifepowers.app.ui.components.SoftCard
import com.lifepowers.app.ui.components.TextLink
import com.lifepowers.app.ui.theme.DeepPink
import com.lifepowers.app.ui.theme.HairLine
import com.lifepowers.app.ui.theme.HotPink
import com.lifepowers.app.ui.theme.Ink
import com.lifepowers.app.ui.theme.Muted

/** Withings scale and blood pressure cuff: setup steps, the developer app details, and sign in. */
@Composable
fun WithingsScreen(onBack: () -> Unit, viewModel: WithingsViewModel = hiltViewModel()) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val progress by viewModel.progress.collectAsStateWithLifecycle()

    val signIn = progress.signInUrl
    if (signIn != null) {
        BackHandler { viewModel.cancel() }
        SignInPage(url = signIn, onAddress = viewModel::onPageAddress, onCancel = viewModel::cancel)
        return
    }

    var clientId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var callback by remember { mutableStateOf(WithingsMapper.DEFAULT_CALLBACK) }
    LaunchedEffect(status.loaded) {
        if (!status.loaded) return@LaunchedEffect
        status.clientId?.let { clientId = it }
        status.callbackUrl?.let { callback = it }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Clouds(CloudPresets.settings)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 30.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ScreenHeader(title = "Withings", titleSize = 28.sp, subline = "Scale and blood pressure cuff") {
                TextLink(text = "Back", onClick = onBack)
            }

            SoftCard(modifier = Modifier.fillMaxWidth(), gap = 10.dp) {
                CardTitle(if (status.connected) "Connected" else "Not connected yet")
                BodyLine(
                    text = if (status.connected) {
                        "Weight, body composition, and blood pressure come straight from Withings each time the app syncs. " +
                            "When the same reading also arrives through Health Connect, the direct one is kept."
                    } else {
                        "Withings may already send weight and blood pressure through Health Connect. Connecting here adds " +
                            "fat mass, muscle, water, bone, and exact cuff readings with pulse."
                    },
                )
                progress.note?.let { msg ->
                    Text(text = msg, color = if (progress.noteOk) Ink else DeepPink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                if (progress.busy) MutedLine(text = "Finishing the sign in")
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    PrimaryButton(
                        text = if (status.connected) "Connect again" else "Connect",
                        onClick = { viewModel.dismissNote(); viewModel.connect() },
                        enabled = !progress.busy && !status.clientId.isNullOrBlank() && status.hasSecret && !status.callbackUrl.isNullOrBlank(),
                    )
                    if (status.connected) {
                        InkButton(text = "Disconnect", onClick = {
                            runCatching { CookieManager.getInstance().removeAllCookies(null) }
                            viewModel.disconnect()
                        })
                    }
                }
            }

            SoftCard(modifier = Modifier.fillMaxWidth(), gap = 10.dp) {
                CardTitle("Your Withings developer app")
                BodyLine(
                    text = "Withings lets each person read their own data through a free developer app. It takes about five minutes, once.",
                )
                Step(1, "On a computer, go to developer.withings.com and sign in with the same account your scale and cuff use.")
                Step(2, "Open the developer dashboard and create an application. Choose the Public API, not the medical cloud.")
                Step(3, "For the callback URL, enter the address shown below exactly. It never has to open; the app catches it.")
                Step(4, "Copy the client ID and the client secret from the dashboard into the boxes below, then Save.")
                Step(5, "Tap Connect, sign in to Withings, and allow access.")
                MutedLine(
                    text = "If the dashboard does not accept the address below, use any https address on a website you own, and put the same one here.",
                )

                Field(value = clientId, onChange = { clientId = it }, label = "Client ID")
                Field(
                    value = secret,
                    onChange = { secret = it },
                    label = if (status.hasSecret) "Client secret saved. Type to replace it." else "Client secret",
                    hidden = true,
                )
                Field(value = callback, onChange = { callback = it }, label = "Callback URL", keyboard = KeyboardType.Uri)
                InkButton(text = "Save", onClick = {
                    viewModel.save(clientId, secret, callback)
                    secret = ""
                })
                MutedLine(text = "These details and the sign in stay encrypted on this phone and are never put in backups.")
            }
        }
    }
}

@Composable
private fun Step(n: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = "$n.", color = DeepPink, fontSize = 13.sp, fontWeight = FontWeight.Black)
        BodyLine(text = text, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, label: String, hidden: Boolean = false, keyboard: KeyboardType = KeyboardType.Text) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(label, color = Muted, fontSize = 13.sp) },
        label = { Text(label, fontSize = 12.sp) },
        singleLine = true,
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (hidden) KeyboardType.Password else keyboard,
            autoCorrectEnabled = false,
        ),
        shape = RoundedCornerShape(16.dp),
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = HotPink, unfocusedBorderColor = HairLine, cursorColor = HotPink),
    )
}

/** The Withings sign in page inside the app. The callback address is caught before it loads. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SignInPage(url: String, onAddress: (String) -> Boolean, onCancel: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "Sign in to Withings", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Black)
            TextLink(text = "Cancel", onClick = onCancel)
        }
        AndroidView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.isForMainFrame && onAddress(request.url.toString())

                        override fun onPageStarted(view: WebView, address: String?, favicon: Bitmap?) {
                            if (address != null && onAddress(address)) view.stopLoading() else super.onPageStarted(view, address, favicon)
                        }
                    }
                    loadUrl(url)
                }
            },
            onRelease = { it.stopLoading(); it.destroy() },
        )
    }
}
