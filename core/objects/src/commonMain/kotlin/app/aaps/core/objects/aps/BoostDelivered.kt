package app.aaps.core.objects.aps

import app.aaps.core.objects.extensions.with
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Boost writes its record before the loop applies the bolus constraints and the pump rounds the dose, so it
 * can only say what it proposes. Once the pump reports an SMB, the device status says what was given.
 */
object BoostDelivered {

    private val PROPOSES_SMB = Regex("^Proposes [0-9]+\\.[0-9]{2} U now")

    /** [boost] with `dose.deliveredSmbU` set; unchanged when nothing was delivered. */
    fun record(boost: JsonObject, deliveredU: Double?): JsonObject {
        if (deliveredU == null) return boost
        val dose = boost["dose"] as? JsonObject ?: JsonObject(emptyMap())
        return boost.with { put("dose", dose.with { put("deliveredSmbU", (deliveredU * 1000).roundToLong() / 1000.0) }) }
    }

    /** The reason with "Proposes X U now" replaced by "Gave Y U now" once the pump has delivered Y. */
    fun reason(reason: String, deliveredU: Double?): String =
        if (deliveredU == null) reason else PROPOSES_SMB.replaceFirst(reason, "Gave ${units2(deliveredU)} U now")

    /** Two decimals without String.format, which common code does not have. */
    fun units2(u: Double): String {
        val c = (abs(u) * 100).roundToLong()
        return "${if (u < 0 && c > 0) "-" else ""}${c / 100}.${(c % 100).toString().padStart(2, '0')}"
    }
}
