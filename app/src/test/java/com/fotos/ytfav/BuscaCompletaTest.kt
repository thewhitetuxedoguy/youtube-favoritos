package com.fotos.ytfav

import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.*

/** Quando a busca curta de um vídeo falha, vale repetir com a completa? */
class BuscaCompletaTest {
    @Test fun repeteQuandoPodeResolver() {
        assertTrue(NpExtract.tryFull(ParsingException("mudou o formato"), false))
        assertTrue(NpExtract.tryFull(ParsingException("x", QuickLinks.Skipped("y")), false))
        assertTrue(NpExtract.tryFull(QuickLinks.Skipped("y"), false))
        // Aviso de robô ou "tente mais tarde": só com identificação antiga.
        for (e in listOf(SignInConfirmNotBotException("robô"), ContentNotAvailableException("tente mais tarde"))) {
            assertTrue(NpExtract.tryFull(e, true)); assertFalse(NpExtract.tryFull(e, false))
        }
    }

    @Test fun naoInsisteQuandoARespostaEDefinitiva() {
        for (e in listOf(SocketTimeoutException(), ExtractionException("x", java.net.UnknownHostException()), ReCaptchaException("429", "u"),
            PrivateContentException("privado"), PaidContentException("só membros"), GeographicRestrictionException("país"), AgeRestrictedContentException("idade")))
            assertFalse(e.toString(), NpExtract.tryFull(e, true))
    }
}
