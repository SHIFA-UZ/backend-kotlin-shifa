package com.shifa.patients.domain

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Converter

/** The on-the-wire and stored source id: `apple_health` or `health_connect`. */
enum class WearableSampleSource(val wire: String) {
    APPLE_HEALTH("apple_health"),
    HEALTH_CONNECT("health_connect");

    companion object {
        fun fromWire(value: String): WearableSampleSource =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("source must be apple_health or health_connect")
    }
}

@Converter
class WearableSampleSourceConverter : AttributeConverter<WearableSampleSource, String> {
    override fun convertToDatabaseColumn(attribute: WearableSampleSource?): String? = attribute?.wire

    override fun convertToEntityAttribute(dbData: String?): WearableSampleSource? =
        dbData?.let(WearableSampleSource::fromWire)
}
