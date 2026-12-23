package inc.`fun`.joyride.live

import org.json.JSONObject

/**
 * Pure parser/validator for the `batch` tool plan (max 12 sequential steps, nested batch rejected).
 * Each step is later executed through the exact same SafetyGate + tool executor as a direct call.
 */
object BatchSteps {
    const val MAX_STEPS = 12

    data class Step(val tool: String, val args: JSONObject)

    data class Parsed(val steps: List<Step> = emptyList(), val error: String? = null)

    fun parse(args: JSONObject): Parsed {
        val raw = args.optJSONArray("steps")
            ?: return Parsed(error = "steps 배열이 필요합니다 (1..$MAX_STEPS 단계)")
        if (raw.length() == 0) return Parsed(error = "steps 배열이 비어 있습니다")
        if (raw.length() > MAX_STEPS) return Parsed(error = "batch는 최대 ${MAX_STEPS}단계까지 실행할 수 있습니다")
        val steps = ArrayList<Step>(raw.length())
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: return Parsed(error = "steps[$i]는 {tool, args} 객체여야 합니다")
            val tool = item.optString("tool", "").trim()
            if (tool.isEmpty()) return Parsed(error = "steps[$i].tool이 비어 있습니다")
            if (tool == GeminiLiveTools.BATCH) return Parsed(error = "batch 안에 batch를 중첩할 수 없습니다")
            if (tool !in GeminiLiveTools.NAMES) return Parsed(error = "알 수 없는 도구: $tool")
            val argsObj = when (val a = item.opt("args")) {
                is JSONObject -> a
                is String -> runCatching { JSONObject(a) }.getOrNull() ?: JSONObject()
                else -> JSONObject()
            }
            steps.add(Step(tool, argsObj))
        }
        return Parsed(steps)
    }
}
