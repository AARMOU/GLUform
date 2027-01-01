package com.gluform.app.assistant

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CostsTest {
    private val sonnet = Prices.of("api.anthropic.com","claude-sonnet-5-6")!!

    @Test fun realJobsFromTheOwnersLogAreUsed() {
        // Totals from the diagnostics of December 31, 2026.
        assertEquals(0.2299,sonnet.cost(Usage(27587,70015,6365,15184)),0.0001)
        val second = Usage(5454+4328+38068+3785+26112,26002+6621+79452+6621+39726,482,8815+2484+8152+1227+6369)
        assertEquals(0.4430,sonnet.cost(second),0.0002)
        // Both would have fallen inside the first estimate, before there is any history.
        val a = Estimator.build(22,sonnet,emptyList()); val b = Estimator.build(30,sonnet,emptyList())
        assertTrue("$a",12 in a.callsLow..a.callsHigh && 0.2299 in a.low!!..a.high!!)
        assertTrue("$b",26 in b.callsLow..b.callsHigh && 0.4430 in b.low!!..b.high!!)
    }

    @Test fun unknownModelsNeverShowAMadeUpPrice() {
        assertNull(Prices.of("api.openai.com","claude-sonnet-5-6"))
        assertNull(Prices.of("api.anthropic.com","claude-sonnet-9"))
        assertNotNull(Prices.of("API.anthropic.com","claude-opus-5-6-20261201"))
        assertTrue(Estimator.build(5,null,emptyList()).label().contains("price unknown"))
        val s = Spend().plus(Usage(1,1,1,1),null)
        assertEquals("1 call",s.label())
    }

    @Test fun estimatesLearnFromTheOwnersFinishedJobs() {
        val past = List(4) { Ledger.Done("m",20,10,0.10) }
        val e = Estimator.build(20,sonnet,past)
        assertEquals(4,e.basedOn)
        assertTrue("$e",10 in e.callsLow..e.callsHigh && 0.10 in e.low!!..e.high!!)
        assertTrue(e.callsHigh-e.callsLow < Estimator.build(20,sonnet,emptyList()).let { it.callsHigh-it.callsLow })
        assertTrue(Estimator.build(3,sonnet,emptyList(),1).high!! > Estimator.build(3,sonnet,emptyList()).high!!)
    }

    @Test fun theLedgerSurvivesATornLineAndCountsMonths() {
        val dir = Files.createTempDirectory("ledger").toFile()
        try {
            val file = java.io.File(dir,"usage.jsonl")
            val now = 1_798_761_000_000L
            Ledger(file).call("j","claude-sonnet-5-6",Usage(1000,0,0,1000),sonnet,now)
            file.appendText("{\"t\":17987")
            val again = Ledger(file)
            again.call("j","claude-sonnet-5-6",Usage(1000,0,0,1000,false),sonnet,now)
            again.call("j","claude-sonnet-5-6",Usage(1000,0,0,1000),sonnet,now-40L*86_400_000)
            again.finished("j","claude-sonnet-5-6",4,Spend(2,0.02))
            again.finished("j","claude-sonnet-5-6",9,Spend(5,0.05))
            val read = Ledger(file)
            assertEquals(3,read.totals().calls)
            assertEquals(1,read.totals().guessed)
            assertEquals(0.036,read.totals().cost,1e-9)
            assertEquals(2,read.month(now).calls)
            assertEquals(listOf(Ledger.Done("claude-sonnet-5-6",9,5,0.05)),read.history("claude-sonnet-5-6"))
            assertFalse(file.readText().contains("question"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun cachedTokensAreNotChargedTwice() {
        val openai = Usage.of(Protocol.CHAT,JSONObject("""{"prompt_tokens":100,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":80}}"""))
        assertEquals(Usage(20,80,0,5),openai)
        assertEquals(Usage(7,50,3,9),Usage.of(Protocol.MESSAGES,JSONObject("""{"input_tokens":7,"cache_read_input_tokens":50,"cache_creation_input_tokens":3,"output_tokens":9}""")))
        assertEquals("\$0.10–\$0.25",Money.range(0.1,0.25))
        assertEquals("up to \$0.02",Money.range(0.001,0.02))
    }
}
