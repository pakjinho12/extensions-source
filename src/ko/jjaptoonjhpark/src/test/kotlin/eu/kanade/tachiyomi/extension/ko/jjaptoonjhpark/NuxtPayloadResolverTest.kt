package eu.kanade.tachiyomi.extension.ko.jjaptoonjhpark

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NuxtPayloadResolverTest {

    @Test
    fun resolvesChapterDataThroughNuxtReferences() {
        val payload = Json.parseToJsonElement(
            """
            [
              ["ShallowReactive", 1],
              {"data": 2},
              ["ShallowReactive", 3],
              {"comic-detail:1998": 4},
              {"chapters": 5},
              [6],
              {"ord": 7, "name": 8},
              1,
              "0001 - 1화"
            ]
            """.trimIndent(),
        ).jsonArray

        val root = payload[1].jsonObject
        val resolved = NuxtPayloadResolver(payload)
            .resolveReference(root["data"])!!
            .jsonObject
        val chapter = resolved["comic-detail:1998"]!!
            .jsonObject["chapters"]!!
            .jsonArray.single()
            .jsonObject

        assertEquals(1, chapter["ord"]!!.jsonPrimitive.int)
        assertEquals("0001 - 1화", chapter["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun rejectsNonReferenceValues() {
        val payload = Json.parseToJsonElement("[0]").jsonArray

        assertNull(NuxtPayloadResolver(payload).resolveReference(null))
    }
}
