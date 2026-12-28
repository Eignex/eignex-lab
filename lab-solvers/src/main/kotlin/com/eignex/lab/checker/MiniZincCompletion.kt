package com.eignex.lab.checker

import com.eignex.lab.reference.ExactObjective
import kotlinx.serialization.json.*

/** Only model-level, ground DZN values can restrict the checker. Never evaluate producer-supplied expressions. */
internal data class MiniZincCompletion(val data: String, val method: String, val objective: Int?) {
    /** Pin the actual source objective before flattening, including when it is a compound expression.
     * MiniZinc defines _objective from the solve item. int_eq also requires integer arithmetic. */
    val objectiveConstraint get() = objective?.let { "constraint int_eq(_objective, $it);\n" }

    /** Discard search annotations and the optimisation directive. Only feasibility remains. */
    fun residual(flat: String): String? {
        val text = flat.lineSequence().dropWhile { it.isBlank() || it.startsWith('%') }.joinToString("\n").trimEnd()
        val solve = text.substringAfterLast('\n')
        val body = text.dropLast(solve.length)
        if (!solve.startsWith("solve ") || ';' in solve.dropLast(1) || OTHER_SOLVE.containsMatchIn(body)) return null
        if (FLOAT.containsMatchIn(body)) return null
        val goal = GOAL.find(solve) ?: return null
        val (kind, variable) = goal.destructured
        if (kind == "satisfy") {
            if (variable.isNotEmpty()) return null
            // The compiler replaces an inconsistent optimisation instance with this canonical contradiction.
            if (method != "sat" && !body.lineSequence().any { it == "constraint bool_eq(false,true);" }) return null
            return body + "solve satisfy;\n"
        }
        if (variable.isEmpty() || kind != method + "imize" || objective == null) return null
        return body + "solve satisfy;\n"
    }

    companion object {
        private val OTHER_SOLVE = Regex("""(?m)^\s*solve\s""")
        private val GOAL = Regex("""\s(satisfy|minimize|maximize)(?:\s+([A-Za-z_][A-Za-z_0-9]*))?;$""")
        private val FLOAT = Regex("""\bfloat\b|\bfloat_|\bint2float\b|\d\.\d""")
        private val NAME = Regex("""[A-Za-z_][A-Za-z_0-9]*""")
        // The compiler checks shape, index sets and types. Only literal tokens and array constructors
        // are admitted here. A minus sign has to start a signed literal, never a subtraction.
        private val SUBTRACTION = Regex("""[0-9a-z)}\]]\s*-""")
        private val VALUE = Regex("""(?:-?[0-9]+|true|false|array[1-6]d|\.\.|[\s\[\](){},:|])++""")
        private const val LIMIT = 2_147_483_646

        fun bind(case: CheckCase, schema: JsonObject): MiniZincCompletion {
            require(schema["type"] == JsonPrimitive("interface") && schema["input"]?.jsonObject?.isEmpty() == true) {
                "incomplete MiniZinc instance"
            }
            require(schema["included_files"]?.jsonArray?.isEmpty() == true) { "unverified non-library includes" }
            val method = schema.getValue("method").jsonPrimitive.content
            require(when (case.field("kind")) {
                "satisfy" -> method == "sat"
                "optimize" -> method in listOf("min", "max") &&
                    (case.field("maximize") == null || case.field("maximize") == (method == "max").toString())
                else -> false
            }) { "record and source solve items disagree" }
            val outputs = schema.getValue("output").jsonObject
            require(outputs.isNotEmpty() && outputs.values.all {
                it.jsonObject["type"]?.jsonPrimitive?.content in listOf("int", "bool") &&
                    it.jsonObject["optional"] != JsonPrimitive(true)
            }) { "requires nonempty, non-optional discrete model outputs" }

            val values = linkedMapOf<String, String>()
            val witness = case.witness.lineSequence().filterNot { it.trimStart().startsWith('%') }.joinToString("\n").trim()
            require(witness.endsWith(';')) { "incomplete MiniZinc witness" }
            for (item in witness.dropLast(1).splitToSequence(';')) {
                val name = item.substringBefore('=').trim()
                val value = item.substringAfter('=', "").trim()
                require(NAME.matches(name) && (name in outputs || name == "_objective") && name !in values &&
                    VALUE.matches(value) && !SUBTRACTION.containsMatchIn(value)) {
                    "expected unique assignments to ground integer or Boolean DZN values"
                }
                values[name] = value
            }
            val rendered = values.remove("_objective")
            require(values.keys == outputs.keys) { "witness does not assign exactly the model outputs" }
            val objective = if (method == "sat") {
                require(rendered == null && case.claimedObjective == null) { "unexpected satisfaction objective" }
                null
            } else {
                val claim = case.claimedObjective?.let(ExactObjective::parse)?.toString()?.toIntOrNull()
                require(claim != null && claim in -LIMIT..LIMIT) { "requires an exact Gecode integer objective" }
                require(rendered == null || rendered.toIntOrNull() == claim) { "record and witness objectives disagree" }
                claim
            }
            return MiniZincCompletion(values.entries.joinToString("\n") { (k, v) -> "$k = $v;" }, method, objective)
        }
    }
}
