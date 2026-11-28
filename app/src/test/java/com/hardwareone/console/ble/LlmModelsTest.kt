package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `llmmodels json` schema 2 (System_LLMCommands.cpp): rows are objects, loaded by `id`. */
class LlmModelsTest {

    @Test
    fun parsesSchema2Rows() {
        val models = LlmStatus.parseModels(
            """{"schema":2,"models":[
                {"id":"tiny.bin","name":"Tiny Stories","backend":"onboard","sizeKB":2048,"storage":"internal","available":true},
                {"id":"/sd/llm/big model.bin","name":"Big","backend":"onboard","sizeKB":90000,"storage":"sd","available":false},
                {"id":"","name":"no id"}
            ]}""",
        )!!
        assertEquals(2, models.size)
        assertEquals("tiny.bin", models[0].id)
        assertEquals("Tiny Stories", models[0].name)
        assertEquals(2048L, models[0].sizeKb)
        assertTrue(models[0].available)
        assertEquals("sd", models[1].storage)
        assertFalse(models[1].available)
        // An id with a space is sent quoted.
        assertEquals("\"/sd/llm/big model.bin\"", CommandReply.token(models[1].id))
    }

    @Test
    fun nameFallsBackToId() {
        val m = LlmStatus.parseModels("""{"schema":2,"models":[{"id":"x.bin"}]}""")!!.single()
        assertEquals("x.bin", m.name)
        assertTrue(m.available)
    }

    @Test
    fun rejectsNonModelsReplies() {
        assertNull(LlmStatus.parseModels("Error: Unknown command"))
        assertNull(LlmStatus.parseModels("""{"schema":1,"state":"READY"}"""))
        // Schema 1 string rows are not models any more.
        assertEquals(emptyList<LlmModel>(), LlmStatus.parseModels("""{"models":["tiny.bin"]}"""))
    }
}
