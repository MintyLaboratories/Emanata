package minty.emanata.theme

import java.io.ByteArrayOutputStream

/**
 * Writes a compiled resource table (resources.arsc) holding only color values, to load over the
 * app's own resources with a ResourcesLoader: same package and type IDs, so each entry replaces the
 * app's color of that ID. Each [Config] becomes one type chunk; a loader's entry wins over the app's
 * of the same configuration, and over a less specific one.
 */
object ColorTable {
    /** A resource configuration: any, or night mode, from [sdk] on (0: any version). */
    data class Config(val night: Boolean, val sdk: Int = 0)

    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_TABLE_TYPE = 0x0002
    private const val RES_TABLE_PACKAGE_TYPE = 0x0200
    private const val RES_TABLE_TYPE_TYPE = 0x0201
    private const val RES_TABLE_TYPE_SPEC_TYPE = 0x0202
    private const val UTF8_FLAG = 0x100
    private const val PACKAGE_HEADER = 288
    private const val CONFIG_SIZE = 64
    private const val TYPE_HEADER = 20 + CONFIG_SIZE
    private const val NO_ENTRY = -1
    private const val TYPE_INT_COLOR_ARGB8 = 0x1C
    private const val CONFIG_UI_MODE = 0x1000
    private const val UI_MODE_NIGHT_YES = 0x20

    /**
     * The table: package [packageId] named [packageName], one type [typeId] ("color"); [names] by entry
     * index, and per configuration the color of each entry index it sets.
     */
    fun build(packageId: Int, packageName: String, typeId: Int, names: Map<Int, String>, values: Map<Config, Map<Int, Int>>): ByteArray {
        require(typeId in 1..255 && packageId in 1..255 && names.isNotEmpty())
        val count = names.keys.max() + 1
        val keyIndex = names.keys.sorted().withIndex().associate { (i, entry) -> entry to i }
        val keyPool = stringPool(names.keys.sorted().map { names.getValue(it) })
        // Type names by ID: placeholders up to "color".
        val typePool = stringPool((1 until typeId).map { "t$it" } + "color")
        val spec = Out().apply {
            header(RES_TABLE_TYPE_SPEC_TYPE, 16, 16 + 4 * count)
            u8(typeId); u8(0); u16(values.size); u32(count)
            for (i in 0 until count) u32(if (i in names) CONFIG_UI_MODE else 0)
        }.bytes()
        val types = values.map { (config, colors) ->
            val entries = colors.keys.filter { it in names }.sorted()
            val entriesStart = TYPE_HEADER + 4 * count
            Out().apply {
                header(RES_TABLE_TYPE_TYPE, TYPE_HEADER, entriesStart + 16 * entries.size)
                u8(typeId); u8(0); u16(0); u32(count); u32(entriesStart)
                config(config)
                val offsets = entries.withIndex().associate { (i, e) -> e to 16 * i }
                for (i in 0 until count) u32(offsets[i] ?: NO_ENTRY)
                for (e in entries) {
                    u16(8); u16(0); u32(keyIndex.getValue(e)) // entry: size, flags, key
                    u16(8); u8(0); u8(TYPE_INT_COLOR_ARGB8); u32(colors.getValue(e)) // value
                }
            }.bytes()
        }
        val body = typePool + keyPool + spec + types.fold(ByteArray(0)) { a, b -> a + b }
        val pkg = Out().apply {
            header(RES_TABLE_PACKAGE_TYPE, PACKAGE_HEADER, PACKAGE_HEADER + body.size)
            u32(packageId)
            val name = packageName.take(127)
            for (i in 0 until 128) u16(if (i < name.length) name[i].code else 0)
            u32(PACKAGE_HEADER) // type strings
            u32(typeId) // last public type
            u32(PACKAGE_HEADER + typePool.size) // key strings
            u32(names.size) // last public key
            u32(0) // type ID offset
            bytes(body)
        }.bytes()
        val globals = stringPool(emptyList())
        return Out().apply {
            header(RES_TABLE_TYPE, 12, 12 + globals.size + pkg.size)
            u32(1)
            bytes(globals)
            bytes(pkg)
        }.bytes()
    }

    private fun Out.config(config: Config) {
        val c = ByteArray(CONFIG_SIZE)
        c[0] = CONFIG_SIZE.toByte()
        c[24] = (config.sdk and 0xFF).toByte()
        c[25] = (config.sdk shr 8 and 0xFF).toByte()
        if (config.night) c[29] = UI_MODE_NIGHT_YES.toByte()
        bytes(c)
    }

    /** A UTF-8 string pool of [strings], each of fewer than 128 bytes. */
    private fun stringPool(strings: List<String>): ByteArray {
        val data = Out()
        val offsets = ArrayList<Int>()
        for (s in strings) {
            val b = s.toByteArray(Charsets.UTF_8)
            require(b.size < 128) { "name too long: $s" }
            offsets += data.size
            data.u8(s.length); data.u8(b.size); data.bytes(b); data.u8(0)
        }
        while (data.size % 4 != 0) data.u8(0)
        val stringsStart = 28 + 4 * strings.size
        return Out().apply {
            header(RES_STRING_POOL_TYPE, 28, stringsStart + data.size)
            u32(strings.size); u32(0); u32(UTF8_FLAG); u32(if (strings.isEmpty()) 0 else stringsStart); u32(0)
            for (o in offsets) u32(o)
            bytes(data.bytes())
        }.bytes()
    }

    /** Little-endian output. */
    private class Out {
        private val out = ByteArrayOutputStream()
        val size get() = out.size()
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) { u8(v); u8(v shr 8) }
        fun u32(v: Int) { u16(v); u16(v shr 16) }
        fun bytes(b: ByteArray) = out.write(b)
        fun header(type: Int, headerSize: Int, size: Int) { u16(type); u16(headerSize); u32(size) }
        fun bytes(): ByteArray = out.toByteArray()
    }
}
