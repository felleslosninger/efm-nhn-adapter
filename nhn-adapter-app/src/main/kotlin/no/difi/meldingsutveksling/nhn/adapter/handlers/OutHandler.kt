package no.difi.meldingsutveksling.nhn.adapter.handlers

import io.swagger.v3.oas.annotations.Parameter
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import no.difi.meldingsutveksling.domain.sbdh.StandardBusinessDocument
import no.difi.meldingsutveksling.nhn.adapter.audit.AuditLogService
import no.difi.meldingsutveksling.nhn.adapter.audit.NHNAdapterAuditIdentifier
import no.difi.meldingsutveksling.nhn.adapter.errors.ClientInputException
import no.difi.meldingsutveksling.nhn.adapter.errors.DialogmeldingNotFoundException
import no.difi.meldingsutveksling.nhn.adapter.errors.UploadTimeoutException
import no.difi.meldingsutveksling.nhn.adapter.errors.fromMshData
import no.difi.meldingsutveksling.nhn.adapter.extensions.dialogmelding
import no.difi.meldingsutveksling.nhn.adapter.extensions.dialogmeldingKvittering
import no.difi.meldingsutveksling.nhn.adapter.extensions.receiverHerId
import no.difi.meldingsutveksling.nhn.adapter.extensions.senderHerId
import no.difi.meldingsutveksling.nhn.adapter.extensions.textPlain
import no.difi.meldingsutveksling.nhn.adapter.extensions.toClientUuid
import no.difi.meldingsutveksling.nhn.adapter.extensions.toReceiver
import no.difi.meldingsutveksling.nhn.adapter.extensions.toSender
import no.difi.meldingsutveksling.nhn.adapter.integration.adresseregisteret.AdresseregisteretService
import no.difi.meldingsutveksling.nhn.adapter.integration.msh.MshService
import no.difi.meldingsutveksling.nhn.adapter.integration.msh.SendMessageInput
import no.difi.meldingsutveksling.nhn.adapter.messages.BusinessMessageType
import no.difi.meldingsutveksling.nhn.adapter.model.MultipartNames
import no.difi.meldingsutveksling.nhn.adapter.model.serialization.DialogmeldingDeserializer
import no.difi.meldingsutveksling.nhn.adapter.model.toMessageStatus
import no.difi.meldingsutveksling.nhn.adapter.mshconfiguration.MshConfigurationService
import no.difi.meldingsutveksling.nhn.adapter.security.ClientContext
import no.difi.meldingsutveksling.nhn.adapter.security.SecurityService
import no.difi.move.common.dokumentpakking.PartUtils
import no.difi.move.common.dokumentpakking.domain.Document
import no.difi.move.common.io.ResourceUtils
import no.idporten.logging.audit.AuditEntry
import no.kith.xmlstds.dialog._2013_01_23.Dialogmelding
import no.ks.fiks.nhn.ar.rest.model.CommunicationParty
import no.ks.fiks.nhn.msh.ConversationRef
import org.springframework.http.codec.multipart.Part
import org.springframework.util.MultiValueMap
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.json
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

class OutHandler(
    private val jsonMapper: JsonMapper,
    private val mshService: MshService,
    private val parcelService: ParcelService,
    private val auditLogService: AuditLogService,
    private val securityService: SecurityService,
    private val adresseregisteretService: AdresseregisteretService,
    private val largeSendLimiter: LargeSendLimiter,
    private val mshConfigurationService: MshConfigurationService,
    private val maxUploadTime: Duration,
) {
    suspend fun getStatus(messageId: UUID, @Parameter(hidden = true) clientContext: ClientContext): ServerResponse {
        val auditEntry = NHNAdapterAuditIdentifier.GET_STATUS.entry(clientContext).attribute("messageId", messageId)

        auditLogService.log(auditEntry) {
            // Checked again for the sender once it is read from MSH, but no MSH call is made
            // without delegation
            securityService.assertAccessToConsumer(clientContext)
            // Do not rely on MSH to limit status lookups to the client's own messages
            val senderHerId = mshService.getSenderHerId(messageId, clientContext)
            auditEntry.attribute("senderHerId", senderHerId)
            securityService.assertAccessToHerId(clientContext, senderHerId)

            val statusInfos = mshService.getStatus(messageId, clientContext)
            val statuses = fromMshData { statusInfos.map { it.toMessageStatus() } }
            return ServerResponse.ok().json().bodyValueAndAwait(statuses)
        }
    }

    suspend fun sendMessage(
        request: ServerRequest,
        @Parameter(hidden = true) clientContext: ClientContext,
    ): ServerResponse {
        val auditEntry = NHNAdapterAuditIdentifier.SEND_MESSAGE.entry(clientContext)

        auditLogService.log(auditEntry) {
            // A large request waits for a permit before its parts are read and buffered
            val requestSize = request.headers().contentLength().orElse(-1)
            val messageReference =
                largeSendLimiter.limit(requestSize) { permitHeld ->
                    val multipartData = readMultipartData(request)
                    val (sbd, signer) =
                        readForretningsmelding(multipartData.requirePart(MultipartNames.FORRETNINGSMELDING))

                    auditEntry
                        .attribute("type", sbd.type)
                        .attribute("messageId", sbd.messageId)
                        .attribute("conversationId", sbd.conversationId)
                        .attribute("parentId", sbd.parentId)
                        .attribute("senderHerId", sbd.senderHerId)
                        .attribute("receiverHerId", sbd.receiverHerId)

                    // Authorize before any further lookups or decryption of the dokumentpakke
                    val sender = securityService.assertAccessToHerId(clientContext, sbd.senderHerId)
                    mshConfigurationService.ensureRegistered(sbd.senderHerId, clientContext)

                    when (sbd.type) {
                        BusinessMessageType.DIALOGMELDING.type ->
                            sendDialogmelding(sbd, signer, sender, multipartData, permitHeld, clientContext)
                        BusinessMessageType.DIALOGMELDING_KVITTERING.type ->
                            sendApplicationReceipt(sbd, auditEntry, clientContext)
                        else -> throw ClientInputException("Unsupported message type ${sbd.type}")
                    }.also { mshConfigurationService.recordUse(sbd.senderHerId, clientContext) }
                }
            auditEntry.attribute("messageReference", messageReference)

            return ServerResponse.ok().textPlain().bodyValueAndAwait(messageReference.toString())
        }
    }

    /** The parts are stored as they arrive, and are all there when this returns. */
    private suspend fun readMultipartData(request: ServerRequest): MultiValueMap<String, Part> =
        try {
            // Otherwise a stalled upload holds its permit as long as the connection lasts
            withTimeout(maxUploadTime.toMillis()) { request.multipartData().awaitSingle() }
        } catch (_: TimeoutCancellationException) {
            throw UploadTimeoutException("The request was not received within ${maxUploadTime.toSeconds()} seconds")
        }

    /** The SBD, and the business certificate that signed it, which must also have signed the dokumentpakke. */
    private data class Forretningsmelding(val sbd: StandardBusinessDocument, val signer: X509Certificate)

    private suspend fun readForretningsmelding(forretningsmelding: Part): Forretningsmelding {
        // PartUtils.toString blocks until the whole part is read: not allowed on the event loop
        val jweToken = withContext(Dispatchers.IO) { PartUtils.toString(forretningsmelding) }
        val jwsObject = parcelService.decryptAndVerify(jweToken)
        val sbd =
            try {
                jsonMapper.readValue(jwsObject.payload.toString(), StandardBusinessDocument::class.java)
            } catch (e: JacksonException) {
                throw ClientInputException("Invalid forretningsmelding", e)
            }
        return Forretningsmelding(sbd, parcelService.getSigningCertificate(jwsObject))
    }

    private suspend fun sendDialogmelding(
        sbd: StandardBusinessDocument,
        signer: X509Certificate,
        sender: CommunicationParty,
        multipartData: MultiValueMap<String, Part>,
        permitHeld: Boolean,
        clientContext: ClientContext,
    ): String {
        val message = sbd.dialogmelding
        val pasient = message.pasient ?: throw ClientInputException("Dialogmelding is missing pasient")
        val dokumentpakke = multipartData.requirePart(MultipartNames.DOKUMENTPAKKE)
        val receiverParty = adresseregisteretService.lookupByHerId(sbd.receiverHerId)

        val received = withContext(Dispatchers.IO) { parcelService.receiveDokumentpakke(dokumentpakke) }

        suspend fun send(): String =
            withContext(Dispatchers.IO) {
                val documents = parcelService.getAttachments(received, signer)
                val dialogmelding = readDialogmelding(documents, message.hoveddokument)
                DialogmeldingDefaults.apply(dialogmelding, receiverParty)

                val input =
                    SendMessageInput(
                        id = sbd.messageId.toClientUuid("messageId"),
                        sender = sender.toSender(),
                        receiver = receiverParty.toReceiver(pasient),
                        dialogmelding = dialogmelding,
                        vedlegg = documents.filter { it.filename != message.hoveddokument },
                        metadataFiler = message.metadataFiler,
                        conversationRef = sbd.parentId?.let { ConversationRef(it, sbd.conversationId) },
                    )

                mshService.sendMessage(input, clientContext)
            }

        // The ASiC is compressed, so a small request may still unpack to a large message
        return if (permitHeld || received.unpackedSize < largeSendLimiter.threshold) {
            send()
        } else {
            largeSendLimiter.withPermit { send() }
        }
    }

    private suspend fun sendApplicationReceipt(
        sbd: StandardBusinessDocument,
        auditEntry: AuditEntry.AuditEntryBuilder,
        clientContext: ClientContext,
    ): String {
        val receipt = sbd.dialogmeldingKvittering
        auditEntry.attribute("status", receipt.status)
        return withContext(Dispatchers.IO) {
            mshService.sendApplicationReceipt(sbd.senderHerId, receipt, clientContext)
        }
    }

    private fun readDialogmelding(documents: List<Document>, hoveddokument: String): Dialogmelding {
        val document =
            documents.find { it.filename == hoveddokument } ?: throw DialogmeldingNotFoundException(hoveddokument)
        val xml = ResourceUtils.toString(document.resource, StandardCharsets.UTF_8)
        return DialogmeldingDeserializer.deserializeDialogmelding(xml)
    }

    private fun MultiValueMap<String, Part>.requirePart(name: String): Part =
        getFirst(name) ?: throw ClientInputException("Missing multipart part '$name'")
}
