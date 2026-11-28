package com.smartcart.data.http

import com.smartcart.data.ApiResult
import com.smartcart.data.history.HistoryServer
import com.smartcart.model.HistoryBatch
import com.smartcart.model.ImportRequest
import com.smartcart.model.ImportSession
import com.smartcart.model.Order
import com.smartcart.model.OrderPage

/** The server side of an import the phone runs (CR-007): start it, report each app's batch, and manage synced orders. */
class HttpHistoryServer(private val api: ApiClient) : HistoryServer {
    override suspend fun start(request: ImportRequest): ApiResult<ImportSession> =
        api.call("POST", "/v1/history/import", ImportSession.serializer(), encode(ImportRequest.serializer(), request), idempotent = true)

    override suspend fun batch(sessionId: String, batch: HistoryBatch): ApiResult<ImportSession> =
        api.call("POST", "/v1/history/import/$sessionId/batches", ImportSession.serializer(), encode(HistoryBatch.serializer(), batch), idempotent = true)

    override suspend fun orders(): ApiResult<List<Order>> {
        val all = mutableListOf<Order>()
        var cursor: String? = null
        repeat(20) { // at most 1,000 orders, a page of 50 at a time
            val q = "/v1/history/orders?limit=50" + (cursor?.let { "&cursor=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
            when (val r = api.call("GET", q, OrderPage.serializer())) {
                is ApiResult.Failure -> return r
                is ApiResult.Success -> { all += r.value.orders; cursor = r.value.nextCursor ?: return ApiResult.Success(all) }
            }
        }
        return ApiResult.Success(all)
    }

    override suspend fun deleteOrder(orderId: String): ApiResult<Unit> =
        api.call<Unit>("DELETE", "/v1/history/orders/$orderId", null)
}
