package com.example.paymenttempapp

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlinx.coroutines.flow.*

class MainActivity : ComponentActivity() {

    private var webSocketSession: DefaultClientWebSocketSession? = null
    private var heartbeatJob: Job? = null
    private val logMessages = mutableStateListOf<String>()
    private var connectionStatus by mutableStateOf("Disconnected")
    private var channelId: String? = null
    
    // Single payment synchronization mechanism
    private var currentPaymentDeferred: CompletableDeferred<TransactionResult>? = null
    private var currentPaymentRequest: PaymentRequest? = null
    
    // WebSocket client
    private val client = HttpClient(OkHttp) {
        install(WebSockets)
    }
    
    data class PaymentRequest(
        val channelId: String,
        val serverRequestId: String,
        val amount: Int,
        val timeoutMs: Long
    )
    
    /**
     * Activity result launcher for handling payment results from BehPardakht app
     */
    var resultLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val resultBEH = result.data?.extras?.getString("PaymentResult")
                handleTransactionResultBehPardakht(resultBEH ?: "")
            } else {
                addLog("Payment cancelled or failed")
                showToast("Payment cancelled")
                // Send DECLINED response if payment was cancelled
                currentPaymentRequest?.let { req ->
                    lifecycleScope.launch {
                        sendPaymentResponse(req, "DECLINED", null, null, null)
                    }
                }
                currentPaymentRequest = null
                currentPaymentDeferred = null
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val context = LocalContext.current
            val status = connectionStatus
            
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = "P10 POS Client",
                    style = MaterialTheme.typography.headlineMedium
                )
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Status: $status",
                        style = MaterialTheme.typography.bodyMedium,
                        color = when (status) {
                            "Connected" -> MaterialTheme.colorScheme.primary
                            "Disconnected" -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    )
                    
                    Button(onClick = {
                        if (status == "Connected") {
                            disconnectWebSocket()
                        } else {
                            connectWebSocket()
                        }
                    }) {
                        Text(if (status == "Connected") "Disconnect" else "Connect")
                    }
                }

                // Manual payment test button (optional)
                Button(onClick = {
                    val payableAmount = "25000"
                    callBehPardakhtPay(
                        payableAmount = payableAmount,
                        context = context,
                        onStartPay = {
                            addLog("Starting BehPardakht payment for amount: $payableAmount")
                            showToast("Starting payment...")
                        }
                    ) {
                        addLog("Payment completed")
                    }
                }) {
                    Text("Test Payment (Manual)")
                }
                
                Text(
                    text = "Log Messages:",
                    style = MaterialTheme.typography.titleMedium
                )
                
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(logMessages) { message ->
                        Card(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = message,
                                modifier = Modifier.padding(8.dp),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }

        // Connect on app start
        lifecycleScope.launch {
            connectWebSocket()
        }
    }
    
    private fun addLog(message: String) {
        runOnUiThread {
            logMessages.add(0, "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())} - $message")
            if (logMessages.size > 50) {
                logMessages.removeAt(logMessages.size - 1)
            }
        }
    }
    
    private fun showToast(message: String) {
        runOnUiThread {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }
    
    private fun updateConnectionStatus(status: String) {
        runOnUiThread {
            connectionStatus = status
        }
    }

    private fun connectWebSocket() {
        lifecycleScope.launch {
            try {
                addLog("Connecting to WebSocket: ${Constants.WEBSOCKET_URL}")
                updateConnectionStatus("Connecting...")
                
                client.webSocket(
                    urlString = Constants.WEBSOCKET_URL,
                    request = {
                        headers.append("Sec-WebSocket-Protocol", "Bearer ${Constants.JWT_TOKEN}")
                    }
                ) {
                    webSocketSession = this
                    addLog("WebSocket connected")
                    updateConnectionStatus("Connected")
                    showToast("WebSocket connected")
                    
                    // Start heartbeat
                    startHeartbeat()
                    
                    // Listen for messages
                    try {
                        for (frame in incoming) {
                            when (frame) {
                                is Frame.Text -> {
                                    val text = frame.readText()
                                    addLog("Received: $text")
                                    handleMessage(text)
                                }
                                is Frame.Close -> {
                                    addLog("WebSocket closed: ${frame.readReason()}")
                                    break
                                }
                                else -> {}
                            }
                        }
                    } catch (e: Exception) {
                        addLog("Error receiving messages: ${e.message}")
                        e.printStackTrace()
                    } finally {
                        webSocketSession = null
                        stopHeartbeat()
                        updateConnectionStatus("Disconnected")
                        addLog("WebSocket disconnected")
                    }
                }
            } catch (e: Exception) {
                addLog("WebSocket connection failed: ${e.message}")
                updateConnectionStatus("Disconnected")
                showToast("Connection failed: ${e.message}")
                e.printStackTrace()
                
                // Retry connection after 5 seconds
                delay(5000)
                connectWebSocket()
            }
        }
    }
    
    private fun disconnectWebSocket() {
        lifecycleScope.launch {
            try {
                webSocketSession?.close()
            } catch (e: Exception) {
                addLog("Error closing WebSocket: ${e.message}")
            }
        }
    }
    
    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatJob = lifecycleScope.launch {
            while (isActive && webSocketSession != null) {
                delay(Constants.HEARTBEAT_INTERVAL_MS)
                sendHeartbeat()
            }
        }
    }
    
    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }
    
    private suspend fun sendHeartbeat() {
        try {
            val message = JSONObject().apply {
                put("action", "HEARTBEAT")
            }
            webSocketSession?.send(Frame.Text(message.toString()))
            addLog("Sent HEARTBEAT")
        } catch (e: Exception) {
            addLog("Error sending heartbeat: ${e.message}")
        }
    }
    
    private fun handleMessage(text: String) {
        try {
            val json = JSONObject(text)
            val type = json.optString("type", "")
            
            when (type) {
                "HELLO" -> {
                    addLog("Received HELLO from server")
                    showToast("Connected to server")
                }
                "PAIR_CONFIRMED" -> {
                    val confirmedChannelId = json.optString("channelId", "")
                    if (confirmedChannelId.isNotEmpty()) {
                        channelId = confirmedChannelId
                        addLog("Pairing confirmed. ChannelId: $confirmedChannelId")
                        showToast("Paired successfully")
                    }
                }
                "PAYMENT_REQUEST" -> {
                    handlePaymentRequest(json)
                }
                "HEARTBEAT_ACK" -> {
                    addLog("Received HEARTBEAT_ACK")
                }
                "ERROR" -> {
                    val error = json.optString("error", "Unknown error")
                    addLog("Error from server: $error")
                    showToast("Error: $error")
                }
                else -> {
                    addLog("Unknown message type: $type")
                }
            }
        } catch (e: Exception) {
            addLog("Error parsing message: ${e.message}")
            e.printStackTrace()
        }
    }
    
    private fun handlePaymentRequest(json: JSONObject) {
        try {
            val reqChannelId = json.optString("channelId", "")
            val serverRequestId = json.optString("serverRequestId", "")
            val amount = json.optInt("amount", 0)
            val timeoutMs = json.optLong("timeoutMs", 120000L)
            
            if (reqChannelId.isEmpty() || serverRequestId.isEmpty() || amount == 0) {
                addLog("Invalid PAYMENT_REQUEST: missing required fields")
                return
            }
            
            // Check if payment is already in progress
            if (currentPaymentDeferred != null) {
                addLog("Payment already in progress, rejecting new request")
                lifecycleScope.launch {
                    sendPaymentResponse(
                        PaymentRequest(reqChannelId, serverRequestId, amount, timeoutMs),
                        "DECLINED",
                        null,
                        null,
                        null
                    )
                }
                return
            }
            
            val paymentRequest = PaymentRequest(reqChannelId, serverRequestId, amount, timeoutMs)
            currentPaymentRequest = paymentRequest
            
            addLog("Payment request received: Amount=$amount Rials, Timeout=${timeoutMs}ms")
            showToast("Payment request: $amount Rials")
            
            // Create deferred for this payment
            val deferred = CompletableDeferred<TransactionResult>()
            currentPaymentDeferred = deferred
            
            // Trigger BehPardakht payment
            lifecycleScope.launch {
                callBehPardakhtPay(
                    payableAmount = amount.toString(),
                    context = this@MainActivity,
                    onStartPay = {
                        addLog("Starting BehPardakht payment for amount: $amount")
                    }
                ) {
                    addLog("Payment processing completed")
                }
                
                // Wait for payment result with timeout
                val transactionResult = withTimeoutOrNull(timeoutMs) {
                    deferred.await()
                }
                
                val status: String
                val authCode: String?
                val refNum: String?
                val traceNum: String?
                
                if (transactionResult != null) {
                    if (transactionResult.isSuccessTransaction()) {
                        status = "APPROVED"
                        authCode = transactionResult.responseCode ?: ""
                        refNum = transactionResult.referenceNo ?: ""
                        traceNum = transactionResult.trace ?: ""
                        addLog("Payment SUCCESS: Auth=$authCode, RRN=$refNum")
                    } else {
                        status = "DECLINED"
                        authCode = transactionResult.responseCode ?: ""
                        refNum = transactionResult.referenceNo ?: ""
                        traceNum = transactionResult.trace ?: ""
                        addLog("Payment FAILED: Code=$authCode")
                    }
                } else {
                    status = "DECLINED"
                    authCode = null
                    refNum = null
                    traceNum = null
                    addLog("Payment timeout after ${timeoutMs}ms")
                }
                
                sendPaymentResponse(paymentRequest, status, authCode, refNum, traceNum)
                
                // Clean up
                currentPaymentDeferred = null
                currentPaymentRequest = null
            }
        } catch (e: Exception) {
            addLog("Error handling payment request: ${e.message}")
            e.printStackTrace()
            currentPaymentDeferred?.completeExceptionally(e)
            currentPaymentDeferred = null
            currentPaymentRequest = null
        }
    }
    
    private suspend fun sendPaymentResponse(
        request: PaymentRequest,
        status: String,
        authCode: String?,
        refNum: String?,
        traceNum: String?
    ) {
        try {
            val response = JSONObject().apply {
                put("action", "PAYMENT_RESPONSE")
                put("channelId", request.channelId)
                put("serverRequestId", request.serverRequestId)
                put("status", status)
                if (authCode != null) put("authCode", authCode)
                if (refNum != null) put("refNum", refNum)
                if (traceNum != null) put("traceNum", traceNum)
            }
            
            webSocketSession?.send(Frame.Text(response.toString()))
            addLog("Sent PAYMENT_RESPONSE: status=$status, authCode=$authCode")
        } catch (e: Exception) {
            addLog("Error sending payment response: ${e.message}")
            e.printStackTrace()
        }
    }
    
    override fun onDestroy() {
        disconnectWebSocket()
        client.close()
        super.onDestroy()
    }
    
    /**
     * Handles the transaction result from BehPardakht payment app
     */
    private fun handleTransactionResultBehPardakht(result: String) {
        try {
            val transaction = behTransactionDtoConverter(result)
            
            if (transaction == null) {
                addLog("Failed to parse payment result")
                showToast("Payment result parsing failed")
                currentPaymentDeferred?.completeExceptionally(Exception("Failed to parse payment result"))
                return
            }
            
            if (transaction.status == null || transaction.responseCode == null) {
                addLog("Invalid payment result data")
                showToast("Invalid payment result")
                currentPaymentDeferred?.completeExceptionally(Exception("Invalid payment result data"))
                return
            }
            
            // Complete the pending payment request
            currentPaymentDeferred?.complete(transaction)
            
            lifecycleScope.launch {
                if (transaction.isSuccessTransaction()) {
                    addLog("Payment SUCCESS: Amount=${transaction.amount}, Auth=${transaction.responseCode}, RRN=${transaction.referenceNo}")
                    showToast("Payment successful! Amount: ${transaction.amount}")
                } else {
                    addLog("Payment FAILED: Code=${transaction.responseCode}, Reason=${transaction.settleFailReason}")
                    showToast("Payment failed: ${transaction.settleFailReason}")
                }
            }
        } catch (e: Exception) {
            addLog("Error handling payment result: ${e.message}")
            showToast("Error processing payment result")
            currentPaymentDeferred?.completeExceptionally(e)
        }
    }
}
