package org.kreatrix.pushswirl

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.jar.JarFile

/**
 * Release builds run R8, which renames and removes code. Stored data is read back by name, so:
 * - every class Gson reads or writes must be marked [Persisted] (proguard-rules.pro keeps their
 *   fields under their source names: the field names are the JSON keys);
 * - every enum must keep its constant names (they are stored as text and read with valueOf()).
 *
 * The first tests run in every unit-test run. The `releaseBuild*` tests check R8's actual output and
 * run only in `./gradlew testReleaseUnitTest`, which runs R8 first and passes its files in.
 */
class R8KeepRulesTest {

    private val pkg = "org.kreatrix.pushswirl"

    /** The types the app passes to Gson; everything they reach through their fields is serialized too. */
    private val gsonRoots: List<Class<*>> = listOf(
        Session::class.java,              // sessions.json
        ActiveSessionSnapshot::class.java, // active-session snapshot prefs
        ExportData::class.java,           // export / import / auto export
        Tag::class.java,                  // "tags" pref
        CustomSize::class.java,           // "custom_sizes" pref
        Milestone::class.java,            // "milestones" pref
    )

    // ---- Source checks (every run) ----

    @Test
    fun everyClassGsonSerializesIsMarkedPersisted() {
        val unmarked = gsonReachableClasses().filter { !it.isAnnotationPresent(Persisted::class.java) }
        assertTrue(
            "Gson serializes these classes, but they lack @Persisted, so R8 would rename their " +
                "fields in release builds: ${unmarked.map { it.simpleName }}",
            unmarked.isEmpty()
        )
    }

    @Test
    fun everyPersistedClassIsReachableFromAGsonRoot() {
        // Guards the root list above: a new @Persisted class used directly with Gson must be added to it.
        val unreachable = appClasses().filter { it.isAnnotationPresent(Persisted::class.java) } -
            gsonReachableClasses()
        assertTrue("Add these to gsonRoots: ${unreachable.map { it.simpleName }}", unreachable.isEmpty())
    }

    @Test
    fun jsonKeysAreTheDocumentedFormat() {
        // The field names are the file format (FORMAT.md); a rename would break old files and exports.
        val gson = Gson()
        val phase = PhaseData("MEDIUM", 42, 15, 15, 30, 12.5f, 5)
        val config = SessionConfig(custom = mapOf("u" to 5))
        val session = Session("id", config, listOf(phase), 900, 1, listOf("t"), "n", 0)
        val export = ExportData(
            "d", "v", "d0", listOf(MilestoneExport("d", "c")), listOf(TagExport("i", "n", "RED")),
            listOf(SizeExport("i", "n", "TEAL")), listOf(session.toExport())
        )

        fun keys(o: Any) = gson.toJsonTree(o).asJsonObject.keySet()
        fun keys(o: JsonObject, name: String) = o.getAsJsonArray(name)[0].asJsonObject.keySet()

        assertEquals(
            setOf("size", "ttdSeconds", "dilationMinutes", "actionTime", "earlyFinishSecondsRemaining", "depthCm", "pauseSeconds"),
            keys(phase)
        )
        assertEquals(
            setOf("small", "medium", "large", "xl", "actionTime", "recordDepth", "addTagsNoteAtEnd",
                "blindedTtdTimer", "pauseSeconds", "custom"),
            keys(config)
        )
        assertEquals(
            setOf("id", "config", "phases", "totalSeconds", "timestamp", "tagIds", "note", "startTimestamp"),
            keys(session)
        )
        val exportJson = gson.toJsonTree(export).asJsonObject
        assertEquals(
            setOf("exportDate", "appVersion", "day0Date", "milestones", "tags", "sizes", "sessions"),
            exportJson.keySet()
        )
        assertEquals(setOf("date", "comment"), keys(exportJson, "milestones"))
        assertEquals(setOf("id", "name", "color"), keys(exportJson, "tags"))
        assertEquals(setOf("id", "name", "color"), keys(exportJson, "sizes"))
        assertEquals(
            setOf("id", "phases", "totalSeconds", "timestamp", "tagIds", "note", "startTimestamp"),
            keys(exportJson, "sessions")
        )
        assertEquals(setOf("id", "name", "color"), keys(Tag("i", "n", TagColor.RED)))
        assertEquals(setOf("id", "name", "color"), keys(CustomSize("i", "n", SizeColor.TEAL)))
        assertEquals(setOf("date", "comment"), keys(Milestone(1, "c")))
        assertEquals("\"BLUE\"", gson.toJson(TagColor.BLUE))
    }

    // ---- Release build checks (testReleaseUnitTest only) ----

    @Test
    fun releaseBuildKeepsPersistedFieldsAndEnumNames() {
        val seeds = r8File("r8.seeds").readLines().toSet()
        val inOutput = r8File("r8.mapping").readLines()
            .filter { !it.startsWith(" ") && it.contains(" -> ") }.map { it.substringBefore(" -> ") }.toSet()
        val missing = keptNames().flatMap { (cls, fields) ->
            val owner = cls.name
            when {
                // An enum R8 removed as unused stores nothing; the rule only keeps names of live enums.
                cls.isEnum && owner !in inOutput -> emptyList()
                // -keep on @Persisted lists the class itself; -keepclassmembers on enums only the members.
                !cls.isEnum && owner !in seeds -> listOf(owner)
                else -> fields.filter { f -> seeds.none { it.startsWith("$owner: ") && it.endsWith(" $f") } }
                    .map { "$owner.$it" }
            }
        }
        assertTrue("R8 keep rules do not keep: $missing", missing.isEmpty())
    }

    @Test
    fun releaseBuildMappingRenamesNoPersistedName() {
        val mapping = r8File("r8.mapping").readLines()
        val renamed = mutableListOf<String>()
        for ((cls, fields) in keptNames()) {
            val header = mapping.indexOfFirst { it.startsWith("${cls.name} -> ") }
            if (header < 0) continue // not in the mapping: kept and unchanged
            // The class itself may be renamed (enums are): only field names are stored.
            // Member lines are indented; the class section ends at the next unindented line.
            mapping.drop(header + 1).takeWhile { it.startsWith(" ") || it.startsWith("#") }
                .map { it.trim() }
                .filter { line -> !line.startsWith("#") && !line.contains("(") }
                .forEach { line ->
                    val (from, to) = line.split(" -> ")
                    val name = from.substringAfterLast(' ')
                    if (name in fields && name != to) renamed += "${cls.name}: $line"
                }
        }
        assertTrue("R8 renamed persisted names: $renamed", renamed.isEmpty())
    }

    // ---- Helpers ----

    /** Classes of this app Gson reaches from [gsonRoots] through fields, type arguments and arrays. */
    private fun gsonReachableClasses(): Set<Class<*>> {
        val seen = linkedSetOf<Class<*>>()
        fun visit(type: Type) {
            when (type) {
                is Class<*> -> when {
                    type.isArray -> visit(type.componentType!!)
                    type.name.startsWith("$pkg.") && seen.add(type) -> serializedFields(type).forEach { visit(it.genericType) }
                }
                is ParameterizedType -> { visit(type.rawType); type.actualTypeArguments.forEach(::visit) }
                is WildcardType -> type.upperBounds.forEach(::visit)
                is GenericArrayType -> visit(type.genericComponentType)
            }
        }
        gsonRoots.forEach(::visit)
        return seen
    }

    /** Fields Gson reads and writes: non-static, non-transient (enum constants for enums). */
    private fun serializedFields(cls: Class<*>): List<Field> =
        if (cls.isEnum) cls.declaredFields.filter { it.isEnumConstant }
        else cls.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && !Modifier.isTransient(it.modifiers) && !it.isSynthetic
        }

    /** Each class whose names must survive R8, with the field names that must: persisted classes and all enums. */
    private fun keptNames(): Map<Class<*>, Set<String>> =
        appClasses().filter { it.isAnnotationPresent(Persisted::class.java) || it.isEnum }
            .associateWith { cls -> serializedFields(cls).map { it.name }.toSet() }

    /** Every top-level and nested class compiled from this app's main sources. */
    private fun appClasses(): List<Class<*>> {
        // A class directory in debug unit tests, a jar in release ones.
        val root = File(Persisted::class.java.protectionDomain!!.codeSource.location.toURI())
        val prefix = pkg.replace('.', '/') + "/"
        val paths = if (root.isDirectory) {
            root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        } else {
            JarFile(root).use { jar -> jar.entries().asSequence().map { it.name }.toList() }
        }
        val names = paths.filter { it.startsWith(prefix) && it.endsWith(".class") }
            .map { it.removeSuffix(".class").replace('/', '.') }
        assertTrue("No app classes found in $root", names.isNotEmpty())
        return names.mapNotNull { name ->
            try { Class.forName(name, false, javaClass.classLoader) } catch (e: LinkageError) { null }
        }
    }

    /** A file R8 wrote in this build, passed in by build.gradle.kts; skips the test outside release tests. */
    private fun r8File(property: String): File {
        val path = System.getProperty(property)
        assumeTrue("Runs in ./gradlew testReleaseUnitTest only", path != null)
        val file = File(path!!)
        assertTrue("R8 output missing: $file", file.isFile)
        return file
    }
}
