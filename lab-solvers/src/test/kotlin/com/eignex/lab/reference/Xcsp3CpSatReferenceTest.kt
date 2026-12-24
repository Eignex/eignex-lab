package com.eignex.lab.reference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class Xcsp3CpSatReferenceTest {
    @Test
    fun `reference records should retain their importer identity`() {
        val output = "v <instantiation><list>x</list><values>5</values></instantiation>\n" +
            """{"exit":"OPTIMAL","version":"${Xcsp3CpSatReference.VERSION}","objective":5,"exactObjective":"5","maximize":true,"cpModelPresolve":true}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")

        assertEquals(true, result.feasible)
        assertEquals(true, result.proven)
        assertEquals(5.0, result.objective)
        assertEquals("5", result.exactObjective)
        assertEquals("true", result.stats["maximize"])
        assertEquals("checked-image", result.stats["referenceVersion"])
    }

    @Test
    fun `unversioned importer proofs should be refused`() {
        val output = """{"exit":"UNSATISFIABLE"}"""

        assertFailsWith<IllegalStateException> {
            Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")
        }
    }

    @Test
    fun `unknown reference records should retain their importer identity`() {
        val output = """{"exit":"UNKNOWN","version":"${Xcsp3CpSatReference.VERSION}"}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")

        assertNull(result.feasible)
        assertEquals(false, result.proven)
        assertEquals("checked-image", result.stats["referenceVersion"])
    }

    @Test
    fun `proofs with incompatible native settings should be undecided`() {
        val output = """{"exit":"UNSATISFIABLE","version":"${Xcsp3CpSatReference.VERSION}","cpModelPresolve":false}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")

        assertNull(result.feasible)
        assertEquals(false, result.proven)
    }

    @Test
    fun `feasible reference claims without source witnesses should be undecided`() {
        val output = """{"exit":"FEASIBLE","version":"${Xcsp3CpSatReference.VERSION}","cpModelPresolve":true}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")

        assertNull(result.feasible)
        assertEquals(false, result.proven)
    }

    @Test
    fun `reference objectives should retain integers beyond binary64 precision`() {
        val output = "o 9007199254740993\nv <instantiation><list>x</list><values>1</values></instantiation>\n" +
            """{"exit":"OPTIMAL","version":"${Xcsp3CpSatReference.VERSION}","objective":9007199254740993,"exactObjective":"9007199254740993","maximize":true,"cpModelPresolve":true,"seed":7,"workers":1}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image")

        assertEquals("9007199254740993", result.exactObjective)
        assertEquals("7", result.stats["referenceSeed"])
        assertEquals("1", result.stats["referenceWorkers"])
    }

    @Test
    fun `failed reference processes should not earn proof credit`() {
        val output = """{"exit":"UNSATISFIABLE","version":"${Xcsp3CpSatReference.VERSION}","cpModelPresolve":true}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image", exit = 137)

        assertNull(result.feasible)
        assertEquals(false, result.proven)
        assertEquals("137", result.stats["referenceExit"])
    }

    @Test
    fun `watchdog termination should not earn proof credit`() {
        val output = """{"exit":"UNSATISFIABLE","version":"${Xcsp3CpSatReference.VERSION}","cpModelPresolve":true}"""

        val result = Xcsp3CpSatReference.parse(emptyList(), output, "checked-image", timedOut = true)

        assertNull(result.feasible)
        assertEquals(false, result.proven)
        assertEquals("true", result.stats["referenceTimeout"])
    }

    @Test
    fun `native xcsp3 runtime preserves virtualenv symlink and records a trusted source-preserving identity`() {
        val dir = com.eignex.lab.testDir("xcsp3-native").toFile()
        val script = java.io.File(dir, "solve.py").apply { writeText("# fake solve.py\n") }
        val systemPython = java.io.File(dir, "system-python").apply {
            writeText(
                """#!/bin/sh
                |case "${'$'}0" in
                |  */venv/bin/python) ;;
                |  *) echo "symlink dereferenced to ${'$'}0" >&2; exit 2 ;;
                |esac
                |if [ "${'$'}1" = "-c" ]; then
                |  printf 'cpmpy=1.1.1,ortools=9.15.6755,pycsp3=2.6.1\n'
                |  exit 0
                |fi
                |printf 'v <instantiation><list>x</list><values>4</values></instantiation>\n'
                |printf '{"exit":"OPTIMAL","version":"${Xcsp3CpSatReference.VERSION}","objective":4,"exactObjective":"4","maximize":true,"cpModelPresolve":true,"seed":3,"workers":1}\n'
                |""".trimMargin(),
            )
            setExecutable(true)
        }
        val venvBin = java.io.File(dir, "venv/bin").apply { mkdirs() }
        val venvPython = java.nio.file.Files.createSymbolicLink(
            java.io.File(venvBin, "python").toPath(),
            systemPython.toPath(),
        ).toFile()
        val xml = java.io.File(dir, "m.xml").apply { writeText("<instance format=\"XCSP3\" type=\"COP\"/>") }
        val result = Xcsp3CpSatReference.run(Instance("m", Format.XCSP3, xml), Budget(5_000), workers = 1, seed = 3,
            nativePython = venvPython.path, nativeSolve = script.path)

        assertEquals(true, result.feasible)
        assertEquals(true, result.proven)
        assertEquals("4", result.exactObjective)
        kotlin.test.assertTrue(result.command.startsWith(venvPython.path), result.command)
        val version = result.stats["referenceVersion"].orEmpty()
        kotlin.test.assertTrue(com.eignex.lab.checker.sourcePreservingXcspIdentity(Xcsp3CpSatReference.VERSION).matches(version), version)
    }
}
