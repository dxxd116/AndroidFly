package dev.androidfly.engine.model

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.math.BigDecimal

/** Parse untrusted responses without accepting duplicate keys, lenient JSON or excessive nesting. */
internal fun strictJson(input: String): JsonElement? = try {
    val reader = JsonReader(StringReader(input)).apply { strictness = Strictness.STRICT }
    val value = readJsonValue(reader, 0)
    if (reader.peek() == JsonToken.END_DOCUMENT) value else null
} catch (_: IOException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun readJsonValue(reader: JsonReader, depth: Int): JsonElement {
    require(depth <= 32)
    return when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> {
            val result = JsonObject()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(!result.has(key))
                result.add(key, readJsonValue(reader, depth + 1))
            }
            reader.endObject()
            result
        }
        JsonToken.BEGIN_ARRAY -> {
            val result = JsonArray()
            reader.beginArray()
            while (reader.hasNext()) result.add(readJsonValue(reader, depth + 1))
            reader.endArray()
            result
        }
        JsonToken.STRING -> JsonPrimitive(reader.nextString())
        JsonToken.NUMBER -> {
            val number = reader.nextString()
            require(number.length <= 128)
            JsonPrimitive(BigDecimal(number))
        }
        JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
        JsonToken.NULL -> {
            reader.nextNull()
            JsonNull.INSTANCE
        }
        else -> throw IllegalArgumentException("Invalid JSON value")
    }
}
