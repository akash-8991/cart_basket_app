package com.smartcart.automation

import com.smartcart.model.Confidence
import com.smartcart.model.OrderStatus

/**
 * One past order as the phone read it from an app's order-history screen (Phase 4.6). Only these fields are
 * ever read: the adapter looks at the order's reference, date, status, items, total and delivery label, and
 * never at the rest of the screen (addresses, phone numbers, payment details), so raw screen text never exists
 * outside the adapter's own reading (threat model A-10). It stays on the phone unless the person syncs, and
 * then only the fields they chose leave it (CR-007).
 */
data class ParsedOrder(
    val providerOrderId: String,
    val orderedAt: String?,
    val status: OrderStatus?,
    val totalMinor: Long?,
    val items: List<ParsedItem>,
    val locationLabel: String?,
    val confidence: Confidence,
    val currency: String = "INR",
)

data class ParsedItem(val name: String, val quantity: Int?, val amountMinor: Long?)
