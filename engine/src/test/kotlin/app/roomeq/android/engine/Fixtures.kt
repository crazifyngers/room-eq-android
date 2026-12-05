package app.roomeq.android.engine

/** Anonymised example sessions kept in the test resources (src/test/resources/sessions): real measurements, ids and times removed. */
object Fixtures {
    fun text(name: String): String? = Fixtures::class.java.getResourceAsStream("/sessions/$name")?.use { it.readBytes().toString(Charsets.UTF_8) }
    fun session(name: String): SavedSession? = text(name)?.let { SessionFile.decode(it) }
    val names = listOf("example-room-1.json", "example-room-2.json", "example-room-3.json", "example-room-4-legacy.json")
}
