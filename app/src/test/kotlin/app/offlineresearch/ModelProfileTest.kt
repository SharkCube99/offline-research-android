package app.offlineresearch

import app.offlineresearch.profiles.AnswerMode
import app.offlineresearch.profiles.ModelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelProfileTest {

    // Unit tests run with the module directory (app/) as the working directory.
    private fun shipped(name: String) = ModelProfile.parse(File("../profiles/$name").readText())

    @Test
    fun shippedProfilesParse() {
        for (name in listOf("low.json", "high.json", "fast.json", "fast-euromoe.json")) {
            val profile = shipped(name)
            assertTrue("$name: model_file must be a GGUF", profile.modelFile.endsWith(".gguf"))
            assertTrue("$name: n_ctx", profile.contextSize > 0)
            // The fast profile searches on the question alone.
            if (name == "fast.json") continue
            assertNotNull("$name: planner", profile.planner)
            assertTrue("$name: planner model must be a GGUF", profile.planner!!.modelFile.endsWith(".gguf"))
        }
    }

    @Test
    fun shippedProfilesLeaveRoomInTheContextForTheAnswer() {
        for (name in listOf("low.json", "high.json", "fast.json", "fast-euromoe.json")) {
            val profile = shipped(name)
            // Passages + answer + about 400 tokens for the contract and the question.
            assertTrue(
                "$name: retrieval budget and max_tokens must fit in n_ctx",
                profile.retrievalBudgetTokens + profile.maxTokens + 400 <= profile.contextSize,
            )
        }
    }

    @Test
    fun shippedProfilesStreamFromFlashByDefault() {
        for (name in listOf("low.json", "high.json", "fast.json", "fast-euromoe.json")) {
            val profile = shipped(name)
            assertTrue("$name: mmap must be on", profile.useMmap)
            assertFalse("$name: mlock must be off", profile.useMlock)
            assertFalse("$name: repack must be off", profile.repack)
        }
    }

    @Test
    fun quickAnswersUseThePlannersModelAndFitItsContext() {
        for (name in listOf("low.json", "high.json")) {
            val profile = shipped(name)
            val quick = profile.quick!!
            assertTrue("$name: fewer passages than a careful answer", quick.retrievalBudgetTokens < profile.retrievalBudgetTokens)
            // Passages + answer + about 400 tokens for the short rules, a long question and a conversion table.
            assertTrue("$name: must fit the planner's context", quick.retrievalBudgetTokens + quick.maxTokens + 400 <= profile.planner!!.contextSize)
            assertTrue("$name: a second model, not the answerer again", profile.planner!!.modelFile != profile.modelFile)
        }
        // No planner, so no small model in memory to answer with.
        assertNull(shipped("fast.json").quick)
    }

    @Test
    fun answerModeParsingIsLenientAndUnknownTextIsNoChoice() {
        assertEquals(AnswerMode.QUICK, AnswerMode.parse(" quick "))
        assertEquals(AnswerMode.CAREFUL, AnswerMode.parse("Careful"))
        assertNull(AnswerMode.parse("turbo"))
        assertNull(AnswerMode.parse(null))
    }

    @Test
    fun theHighProfileStreamsExpertsAndTheOthersUseLlamaCpp() {
        val high = shipped("high.json")
        assertEquals("bmoe", high.engine)
        assertTrue("--moe-stream" in high.engineArgs)
        assertFalse(high.think)
        assertEquals("llama", shipped("low.json").engine)
    }

    @Test
    fun thePlannerKeepsItsOwnPromptSwitchWhateverTheAnswererUses() {
        // The high profile's answerer takes no suffix; the Qwen3 planner still needs its thinking turned off.
        val high = shipped("high.json")
        assertEquals("", high.promptSuffix)
        for (name in listOf("low.json", "high.json", "fast-euromoe.json")) {
            assertEquals(name, "/no_think", shipped(name).planner!!.promptSuffix)
        }
        // The fast profile has no planner: writing searches took a fifth of its time to the first word.
        val fast = shipped("fast.json")
        assertEquals(null, fast.planner)
        assertEquals("\n<think></think>", fast.assistantPrefix)
    }

    @Test
    fun onlyTheExperimentalProfileHasAReranker() {
        for (name in listOf("low.json", "high.json", "fast.json", "fast-euromoe.json")) {
            assertEquals(name, null, shipped(name).reranker)
        }
        val rerank = shipped("fast-rerank.json")
        assertTrue(rerank.reranker!!.modelFile.endsWith(".gguf"))
        assertTrue(rerank.reranker!!.keep < rerank.reranker!!.candidates)
        assertEquals(shipped("fast.json").modelFile, rerank.modelFile)
    }

    @Test
    fun optionalFieldsHaveDefaultsAndUnknownKeysAreIgnored() {
        val profile = ModelProfile.parse(
            """{"name":"t","model_file":"m.gguf","n_ctx":2048,"n_batch":256,"max_tokens":128,
               "temperature":0.7,"top_k":20,"top_p":0.8,"retrieval_budget_tokens":500,"future_field":1}""",
        )
        assertEquals(0, profile.threads)
        assertEquals("auto", profile.chatTemplate)
        assertEquals("", profile.promptSuffix)
        assertTrue(profile.useMmap)
        assertFalse(profile.useMlock)
        assertNull(profile.planner)
    }
}
