package com.tailorshop.counter
import org.junit.Assert.*
import org.junit.Test
class ReportEnglishVoiceTest {
    @Test fun englishAcknowledgementNeverSelectsRussianAndPrefersOffline() {
        val ru=Voices.Option("usual-ru","ru")
        val net=Voices.Option("english-online","en",network=true)
        val local=Voices.Option("english-local","en")
        assertEquals(local,Voices.english(listOf(ru,net,local),true))
        assertEquals(local,Voices.english(listOf(ru,net,local),false))
        assertNull(Voices.english(listOf(ru,net),false))
        assertNull(Voices.english(listOf(ru,local.copy(installed=false)),true))
    }
}
