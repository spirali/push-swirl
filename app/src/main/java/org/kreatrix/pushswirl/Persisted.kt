package org.kreatrix.pushswirl

/**
 * Marks a class that Gson reads or writes by reflection: stored sessions, the active-session
 * snapshot, tags, sizes, milestones and the export format. R8 keeps the fields of these classes
 * under their source names (see `proguard-rules.pro`), because the field names *are* the JSON
 * keys; renaming one would silently lose that data on load and break import of export files.
 *
 * Every class reachable through the fields of a persisted class must carry it too;
 * `R8KeepRulesTest` checks this, and checks the release build's R8 mapping.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class Persisted
