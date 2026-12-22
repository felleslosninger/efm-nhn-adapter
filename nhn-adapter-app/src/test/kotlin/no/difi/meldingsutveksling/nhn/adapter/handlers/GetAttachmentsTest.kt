package no.difi.meldingsutveksling.nhn.adapter.handlers

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.nio.file.NoSuchFileException
import java.security.cert.X509Certificate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import no.difi.asic.AsicWriterFactory
import no.difi.asic.MimeType
import no.difi.asic.SignatureHelper
import no.difi.asic.SignatureMethod
import no.difi.meldingsutveksling.nhn.adapter.IntegrationTestEnvironment
import no.difi.meldingsutveksling.nhn.adapter.errors.ClientInputException
import no.difi.move.common.dokumentpakking.AsicParser
import org.springframework.core.io.ByteArrayResource

private const val PASSWORD = "changeit"
private const val SUBJECT = "CN=sender, O=Digdir, C=NO"

private class Signer(alias: String) {
    private val keyStore = IntegrationTestEnvironment.selfSignedKeyStore(alias, PASSWORD, SUBJECT)
    val certificate = keyStore.getCertificate(alias) as X509Certificate
    val signatureHelper = SignatureHelper(keyStore, alias, PASSWORD)
}

class GetAttachmentsTest :
    DescribeSpec({
        val sender = Signer("sender")
        // Same subject as the sender, but another key and certificate
        val other = Signer("other")

        val parcelService = ParcelService(mockk(), AsicParser(), mockk(), mockk(), mockk(), mockk(), 2, 1000)

        fun signedAsic(signer: Signer, vararg files: String) =
            ByteArrayOutputStream()
                .also { out ->
                    AsicWriterFactory.newFactory(SignatureMethod.CAdES)
                        .newContainer(out)
                        .apply {
                            files.forEach { add(it.toByteArray().inputStream(), it, MimeType.forString("text/plain")) }
                        }
                        .sign(signer.signatureHelper)
                }
                .let { Dokumentpakke(ByteArrayResource(it.toByteArray()), 0) }

        fun unsignedAsic() =
            ByteArrayOutputStream()
                .also { out ->
                    ZipOutputStream(out).use { zip ->
                        zip.putNextEntry(ZipEntry("mimetype"))
                        zip.write("application/vnd.etsi.asic-e+zip".toByteArray())
                        zip.putNextEntry(ZipEntry("a.txt"))
                        zip.write("a".toByteArray())
                    }
                }
                .let { Dokumentpakke(ByteArrayResource(it.toByteArray()), 0) }

        describe("getAttachments") {
            it("returns the files of an ASiC signed by the sender") {
                parcelService.getAttachments(signedAsic(sender, "a.txt", "b.txt"), sender.certificate).map {
                    it.filename to it.resource.contentAsByteArray.decodeToString()
                } shouldBe listOf("a.txt" to "a.txt", "b.txt" to "b.txt")
            }

            it("rejects an ASiC signed by another certificate with the same subject") {
                shouldThrow<ClientInputException> {
                        parcelService.getAttachments(signedAsic(other, "a.txt"), sender.certificate)
                    }
                    .message shouldBe "The dokumentpakke is not signed by the sender of the forretningsmelding"
            }

            it("rejects an unsigned ASiC") {
                shouldThrow<ClientInputException> { parcelService.getAttachments(unsignedAsic(), sender.certificate) }
                    .message shouldBe "The dokumentpakke is not a valid signed ASiC-E"
            }

            it("rejects a truncated ASiC") {
                val asic = signedAsic(sender, "a.txt").asic.contentAsByteArray
                val truncated = Dokumentpakke(ByteArrayResource(asic.copyOf(asic.size / 2)), 0)

                shouldThrow<ClientInputException> { parcelService.getAttachments(truncated, sender.certificate) }
                    .message shouldBe "The dokumentpakke is not a valid signed ASiC-E"
            }

            it("passes on a failure to open the stored dokumentpakke, a server fault") {
                val missing =
                    object : ByteArrayResource(ByteArray(0)) {
                        override fun getInputStream() = throw NoSuchFileException("dph-1.asic.cms")
                    }

                shouldThrow<NoSuchFileException> {
                    parcelService.getAttachments(Dokumentpakke(missing, 0), sender.certificate)
                }
            }

            it("reports the limits of the listener as they are") {
                shouldThrow<ClientInputException> {
                        parcelService.getAttachments(signedAsic(sender, "a.txt", "b.txt", "c.txt"), sender.certificate)
                    }
                    .message shouldBe "The dokumentpakke has more than 2 files"
            }
        }
    })
