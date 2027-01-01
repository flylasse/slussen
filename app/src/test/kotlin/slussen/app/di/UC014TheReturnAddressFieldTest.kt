package slussen.app.di

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.app.ui.consent.ConsentReturn
import slussen.pluginapi.credential.CredentialCheck
import slussen.pluginapi.credential.CredentialInput
import slussen.pluginapi.testfixtures.RecordingRequestGate
import slussen.pluginapi.testfixtures.TestRequestContext
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Secret
import slussen.provider.enablebanking.EnableBankingDataProvider
import slussen.testing.RecordingSlussenLog
import java.security.KeyPairGenerator
import java.util.Base64

/**
 * UC-014 BR-002 with the real part of the Data Provider of this build that needs a Bank Consent, as the composition root
 * lists it (ADR-001 §5): its credentials' form asks for the registered return address (S-B-138), and an entry without a web
 * address there is refused at that field. The key is made for the test; nothing is sent.
 */
@DisplayName("UC-014: Manage Service Credentials, the registered return address with the real part")
class UC014TheReturnAddressFieldTest {
    private val part = EnableBankingDataProvider(RecordingSlussenLog())
    private val fields = part.credentials.form.fields

    private val pem: String = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private.encoded.let {
        "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(it) + "\n-----END PRIVATE KEY-----\n"
    }

    /** The entry as the screen gives it: a field never touched is not in it. */
    private fun input(returnAddress: String?) = CredentialInput(
        mapOf("applicationId" to Secret("00000000-0000-4000-8000-00000000e4e4"), "privateKey" to Secret(pem)) +
            (returnAddress?.let { mapOf("returnAddress" to Secret(it)) } ?: emptyMap()),
    )

    @Test
    @UseCase(id = "UC-014", scenario = "A1: Credentials Refused", businessRules = ["BR-002"])
    @DisplayName("A1 (S-B-138): an entry without a web address as its return address is refused at that field before anything is sent, Slussen's own address included; with one it goes on to the check")
    fun aRefusedReturnAddressAtItsField() = runBlocking {
        val gate = RecordingRequestGate.refusing()
        listOf(null, "", "not an address", ConsentReturn.ownReturnAddress("slussen.app")).forEach {
            assertEquals(CredentialCheck.RefusedAtField("returnAddress"), part.credentials.check(input(it), TestRequestContext(gate)), "$it")
        }
        assertTrue(gate.requests.isEmpty())
        assertEquals("returnAddress", fields.last().key)

        assertTrue(part.credentials.check(input("https://localhost"), TestRequestContext(gate)) is CredentialCheck.StoppedByGate)
        assertEquals(1, gate.requests.size)
    }
}
