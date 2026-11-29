package com.smartcart.server.db

import com.smartcart.server.http.ApiException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.Instant
import javax.sql.DataSource

/** Instants as ISO-8601 strings in stored state (5.7). */
object InstantAsString : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

/** JSON for the "state" columns: tolerant of fields added later, so a newer server can read older rows. */
val StateJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/**
 * Changes one row under a lock (5.7): reads it `FOR UPDATE` with [load], lets [change] work on it, and writes it
 * back with [save], in one transaction — so two instances can't change the same task, quote or import at once.
 *
 * Like the in-memory objects it replaces, what [change] did is kept when it ends with an [ApiException] (a refused
 * request may still have moved the record on, e.g. an approval window that expired is recorded as expired); any
 * other failure rolls everything back. Returns null when there is no such row.
 */
fun <T, R> DataSource.lockedUpdate(load: (Connection) -> T?, save: (Connection, T) -> Unit, change: (T) -> R): R? = transaction { c ->
    val record = load(c) ?: return@transaction null
    val result = try {
        change(record)
    } catch (e: ApiException) {
        save(c, record)
        c.commit()
        throw e
    }
    save(c, record)
    result
}
