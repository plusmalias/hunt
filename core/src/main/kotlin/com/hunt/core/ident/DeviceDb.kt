package com.hunt.core.ident

/**
 * Bundled device-model tables (resources under `/devices`, generated from the Bluetooth SIG
 * assigned numbers and community-collected model IDs — see each file's header). Loaded lazily
 * on first use; every lookup returns null when a table or entry is missing.
 */
object DeviceDb {

    data class Model(val kind: DeviceKind, val brand: String?, val name: String)
    data class Uuid16(val isSigService: Boolean, val name: String)
    data class Appearance(val category: String, val subcategory: String?)

    private val fastPair by lazy { table("fastpair.tsv") { c -> c[0].toInt(16) to Model(kind(c[1]), c[2].ifBlank { null }, c[3]) } }
    private val applePp by lazy { table("apple_pp.tsv") { c -> c[0].toInt(16) to Model(kind(c[1]), "Apple", c[2]) } }
    private val appleActions by lazy { table("apple_actions.tsv") { c -> c[0].toInt(16) to Model(kind(c[1]), "Apple", c[2]) } }
    private val samsungBuds by lazy { table("samsung.tsv") { c -> if (c[0] == "B") c[1].toInt(16) to Model(kind(c[2]), "Samsung", c[3]) else null } }
    private val samsungWatch by lazy { table("samsung.tsv") { c -> if (c[0] == "W") c[1].toInt(16) to Model(kind(c[2]), "Samsung", c[3]) else null } }
    private val uuid16 by lazy { table("uuid16.tsv") { c -> c[0].toInt(16) to Uuid16(c[1] == "S", c[2]) } }
    private val uuid128 by lazy { tableStr("uuid128.tsv") { c -> c[0].lowercase() to Model(kind(c[1]), c[2].ifBlank { null }, c[3]) } }
    private val sigCids by lazy { table("sig_cids.tsv") { c -> c[0].toInt(16) to Model(kind(c[1]), c[2].ifBlank { null }, c[3]) } }
    private val sigSvc16 by lazy { table("sig_svc16.tsv") { c -> c[0].toInt(16) to Model(kind(c[1]), c[2].ifBlank { null }, c[3]) } }
    private val ibeacons by lazy { tableStr("ibeacons.tsv") { c -> c[0].uppercase() to Model(kind(c[1]), c[2].ifBlank { null }, c[3]) } }
    private val appearance by lazy { table("appearance.tsv") { c -> c[0].toInt(16) to Appearance(c[1], c.getOrNull(2)?.ifBlank { null }) } }

    fun fastPairModel(modelId: Int): Model? = fastPair[modelId]
    fun appleAudioModel(model: Int): Model? = applePp[model]
    fun appleNearbyAction(action: Int): Model? = appleActions[action]
    fun samsungBudsModel(model: Int): Model? = samsungBuds[model]
    fun samsungWatchModel(model: Int): Model? = samsungWatch[model]
    fun uuid16(uuid: Int): Uuid16? = uuid16[uuid]
    fun uuid128(uuid: String): Model? = uuid128[uuid.lowercase()]
    fun sigCompany(companyId: Int): Model? = sigCids[companyId]
    fun sigService16(uuid: Int): Model? = sigSvc16[uuid]
    fun iBeacon(uuidHexUpper: String): Model? = ibeacons[uuidHexUpper.uppercase()]
    fun appearance(value: Int): Appearance? = appearance[value] ?: appearance[value and 0xFFC0]

    val fastPairCount: Int get() = fastPair.size
    val uuid16Count: Int get() = uuid16.size
    val uuid128Count: Int get() = uuid128.size
    val sigCompanyCount: Int get() = sigCids.size
    val sigService16Count: Int get() = sigSvc16.size
    val iBeaconCount: Int get() = ibeacons.size
    val appleModelCount: Int get() = applePp.size

    private fun kind(name: String): DeviceKind = runCatching { DeviceKind.valueOf(name) }.getOrDefault(DeviceKind.UNKNOWN)

    private fun <V> table(file: String, parse: (List<String>) -> Pair<Int, V>?): Map<Int, V> {
        val out = HashMap<Int, V>()
        DeviceDb::class.java.getResourceAsStream("/devices/$file")?.bufferedReader()?.useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                runCatching { parse(line.split('\t')) }.getOrNull()?.let { (k, v) -> out.putIfAbsent(k, v) }
            }
        }
        return out
    }

    private fun <V> tableStr(file: String, parse: (List<String>) -> Pair<String, V>?): Map<String, V> {
        val out = HashMap<String, V>()
        DeviceDb::class.java.getResourceAsStream("/devices/$file")?.bufferedReader()?.useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                runCatching { parse(line.split('\t')) }.getOrNull()?.let { (k, v) -> out.putIfAbsent(k, v) }
            }
        }
        return out
    }
}
