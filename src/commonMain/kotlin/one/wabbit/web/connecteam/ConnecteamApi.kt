@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package one.wabbit.web.connecteam

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.delete
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import one.wabbit.web.common.Etiquette
import one.wabbit.web.common.RetryAction
import one.wabbit.web.common.RetryPolicy
import one.wabbit.web.common.Schedule
import one.wabbit.web.common.Timeouts
import one.wabbit.web.common.applyEtiquette
import one.wabbit.web.common.applyTimeouts
import one.wabbit.web.common.parseRetryAfterHeader
import one.wabbit.web.common.runWithRetry
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val ConnecteamJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

const val CONNECTEAM_DEFAULT_BASE_URL: String = "https://api.connecteam.com"
const val CONNECTEAM_AU_BASE_URL: String = "https://api-au.connecteam.com"

@Serializable
data class ConnecteamOAuthTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val scope: String? = null,
)

data class ConnecteamPageRequest(
    val limit: Int? = null,
    val offset: Int? = null,
) {
    init {
        require(limit == null || limit > 0) { "limit must be positive if provided" }
        require(offset == null || offset >= 0) { "offset must be non-negative if provided" }
    }
}

data class ConnecteamListRequest(
    val page: ConnecteamPageRequest = ConnecteamPageRequest(),
    val extraParameters: Map<String, List<String>> = emptyMap(),
) {
    init {
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.flatten().all { it.isNotBlank() }) { "extra parameter values must not be blank" }
    }
}

data class ConnecteamWebhookUpsertRequest(
    val name: String,
    val url: String,
    val featureType: String,
    val eventTypes: List<String>,
    val objectId: Long? = null,
    val isDisabled: Boolean? = null,
    val secretKey: String? = null,
) {
    init {
        require(name.isNotBlank()) { "name must not be blank" }
        require(url.isNotBlank()) { "url must not be blank" }
        require(url.startsWith("https://")) { "url must use HTTPS" }
        require(featureType.isNotBlank()) { "featureType must not be blank" }
        require(eventTypes.isNotEmpty()) { "eventTypes must not be empty" }
        require(eventTypes.all { it.isNotBlank() }) { "eventTypes must not contain blanks" }
        require(secretKey == null || secretKey.isNotBlank()) { "secretKey must not be blank if provided" }
    }

    fun asJsonObject(): JsonObject =
        buildJsonObject {
            put("name", name.trim())
            put("url", url.trim())
            put("featureType", featureType.trim())
            put("eventTypes", JsonArray(eventTypes.map { JsonPrimitive(it.trim()) }))
            objectId?.let { put("objectId", it) }
            isDisabled?.let { put("isDisabled", it) }
            secretKey?.trim()?.takeIf { it.isNotEmpty() }?.let { put("secretKey", it) }
        }
}

data class ConnecteamGenerateUploadUrlRequest(
    val fileName: String,
    val featureType: String,
    val fileTypeHint: String? = null,
) {
    init {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require(featureType.isNotBlank()) { "featureType must not be blank" }
        require(fileTypeHint == null || fileTypeHint.isNotBlank()) { "fileTypeHint must not be blank if provided" }
    }

    fun asJsonObject(): JsonObject =
        buildJsonObject {
            put("fileName", fileName.trim())
            put("featureType", featureType.trim())
            fileTypeHint?.trim()?.takeIf { it.isNotEmpty() }?.let { put("fileTypeHint", it) }
        }
}

data class ConnecteamGeneratedUploadUrl(
    val requestId: String? = null,
    val fileId: String,
    val uploadFileUrl: String,
    val rawResponse: ConnecteamJsonResponse,
)

data class ConnecteamUploadedFile(
    val fileId: String,
    val upload: ConnecteamPlainResponse,
    val finalizeResponse: ConnecteamJsonResponse,
    val metadata: ConnecteamJsonResponse,
)

data class ConnecteamRequestTrace(
    val endpoint: String,
    val url: String,
    val status: Int?,
    val duration: Duration?,
    val responseBody: String?,
    val error: ConnecteamApiError?,
)

sealed interface ConnecteamAuth {
    data class ApiKey(val value: String) : ConnecteamAuth {
        init {
            require(value.isNotBlank()) { "API key must not be blank" }
        }
    }

    data class BearerToken(val value: String) : ConnecteamAuth {
        init {
            require(value.isNotBlank()) { "Bearer token must not be blank" }
        }
    }

    class BearerTokenProvider(val value: suspend () -> String) : ConnecteamAuth
}

data class ConnecteamJsonResponse(
    val url: String,
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val body: JsonElement,
    val duration: Duration,
) {
    fun jsonObjectOrNull(): JsonObject? = body as? JsonObject

    fun requestIdOrNull(): String? =
        jsonObjectOrNull()?.let { json ->
            json["requestId"]?.jsonPrimitive?.contentOrNull ?: json["request_id"]?.jsonPrimitive?.contentOrNull
        }

    fun pagingOffsetOrNull(): Int? =
        jsonObjectOrNull()
            ?.get("paging")
            ?.jsonObject
            ?.get("offset")
            ?.jsonPrimitive
            ?.intOrNull
}

data class ConnecteamPlainResponse(
    val url: String,
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val bodyText: String,
    val duration: Duration,
)

sealed class ConnecteamApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidInput(message: String) : ConnecteamApiError(message)

    class Unauthorized(
        val url: String,
        val status: Int,
        val detail: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : ConnecteamApiError("Unauthorized response $status from $url${detail.withDetailSuffix()}${bodySample.withBodySuffix()}", cause)

    class RateLimit(
        val url: String,
        val retryAfter: String?,
        val detail: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : ConnecteamApiError("Rate limit exceeded for $url${detail.withDetailSuffix()}${bodySample.withBodySuffix()}", cause)

    class Http(
        val url: String,
        val status: Int,
        val detail: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : ConnecteamApiError("HTTP $status from $url${detail.withDetailSuffix()}${bodySample.withBodySuffix()}", cause)

    class Network(
        val url: String,
        cause: Throwable,
    ) : ConnecteamApiError("Network failure talking to $url: ${cause::class.simpleName}: ${cause.message}", cause)

    class Parse(
        val url: String,
        val bodySample: String,
        cause: Throwable,
    ) : ConnecteamApiError(
            "Failed to parse Connecteam response from $url: ${cause::class.simpleName}: ${cause.message}; body sample: ${bodySample.take(256)}",
            cause,
        )
}

typealias ConnecteamRetryPolicy = RetryPolicy<ConnecteamApiError>

fun defaultConnecteamRetryPolicy(): ConnecteamRetryPolicy {
    val schedule =
        Schedule.retries(
            maxRetries = 4,
            baseDelay = 200.milliseconds,
            maxDelay = 5.seconds,
            jitterFactor = 0.2,
        )

    return RetryPolicy(schedule) { error, _ ->
        when (error) {
            is ConnecteamApiError.Network -> RetryAction.Retry()
            is ConnecteamApiError.RateLimit -> RetryAction.Retry(parseRetryAfterHeader(error.retryAfter) ?: 1.seconds)
            is ConnecteamApiError.Http ->
                if (error.status in setOf(500, 502, 503, 504)) RetryAction.Retry() else RetryAction.Stop
            else -> RetryAction.Stop
        }
    }
}

data class ConnecteamClientCredentialsTokenProviderConfig(
    val clientId: String,
    val clientSecret: String,
    val baseUrl: String = CONNECTEAM_DEFAULT_BASE_URL,
    val etiquette: Etiquette = Etiquette("one.wabbit.web.connecteam/0.1"),
    val timeouts: Timeouts = Timeouts(request = 30.seconds, connect = 30.seconds, socket = 30.seconds),
    val retryPolicy: ConnecteamRetryPolicy? = defaultConnecteamRetryPolicy(),
    val refreshSkew: Duration = 30.seconds,
    val onRequestTrace: ((ConnecteamRequestTrace) -> Unit)? = null,
) {
    init {
        require(clientId.isNotBlank()) { "clientId must not be blank" }
        require(clientSecret.isNotBlank()) { "clientSecret must not be blank" }
        require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
    }

    fun tokenUrl(): String = "${baseUrl.trim().trimEnd('/')}/oauth/v1/token"
}

class ConnecteamClientCredentialsTokenProvider(
    private val httpClient: HttpClient,
    private val config: ConnecteamClientCredentialsTokenProviderConfig,
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private var cachedToken: String? = null
    private var expiresAtEpochMillis: Long? = null

    init {
        check(runCatching { httpClient.pluginOrNull(HttpTimeout) }.getOrNull() != null) {
            "HttpTimeout plugin must be installed on the provided HttpClient for per-request timeouts to work."
        }
    }

    suspend fun getAccessToken(forceRefresh: Boolean = false): String =
        mutex.withLock {
            val now = nowEpochMillis()
            val existingToken = cachedToken
            val existingExpiry = expiresAtEpochMillis
            if (!forceRefresh && existingToken != null && existingExpiry != null && now + config.refreshSkew.inWholeMilliseconds < existingExpiry) {
                return existingToken
            }

            val response = requestToken()
            cachedToken = response.accessToken
            expiresAtEpochMillis = response.expiresIn?.let { now + (it * 1000L) }
            response.accessToken
        }

    private suspend fun requestToken(): ConnecteamOAuthTokenResponse {
        val url = config.tokenUrl()
        val execute =
            suspend {
                val start = TimeSource.Monotonic.markNow()
                val response =
                    try {
                        httpClient.post(url) {
                            expectSuccess = false
                            applyEtiquette(config.etiquette)
                            applyTimeouts(config.timeouts)
                            header(HttpHeaders.Authorization, connecteamBasicAuth(config.clientId, config.clientSecret))
                            accept(ContentType.Application.Json)
                            contentType(ContentType.Application.FormUrlEncoded)
                            setBody(FormDataContent(Parameters.build { append("grant_type", "client_credentials") }))
                        }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = ConnecteamApiError.Network(url, t)
                        emitTrace(config.onRequestTrace, "POST /oauth/v1/token", url, null, start.elapsedNow(), null, error)
                        throw error
                    }

                val duration = start.elapsedNow()
                val bodyText = response.readBodyAsText(url)
                val error = response.toConnecteamError(url, bodyText)
                if (error != null) {
                    emitTrace(config.onRequestTrace, "POST /oauth/v1/token", url, response.status.value, duration, bodyText, error)
                    throw error
                }

                val decoded =
                    try {
                        ConnecteamJson.decodeFromString<ConnecteamOAuthTokenResponse>(bodyText)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = ConnecteamApiError.Parse(url, bodyText.safeBodySample(), t)
                        emitTrace(config.onRequestTrace, "POST /oauth/v1/token", url, response.status.value, duration, bodyText, error)
                        throw error
                    }

                emitTrace(config.onRequestTrace, "POST /oauth/v1/token", url, response.status.value, duration, bodyText, null)
                decoded
            }

        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }
}

interface ConnecteamApi {
    data class Config(
        val baseUrl: String = CONNECTEAM_DEFAULT_BASE_URL,
        val auth: ConnecteamAuth,
        val etiquette: Etiquette = Etiquette("one.wabbit.web.connecteam/0.1"),
        val timeouts: Timeouts = Timeouts(request = 30.seconds, connect = 30.seconds, socket = 30.seconds),
        val retryPolicy: ConnecteamRetryPolicy? = defaultConnecteamRetryPolicy(),
        val onRequestTrace: ((ConnecteamRequestTrace) -> Unit)? = null,
    ) {
        init {
            require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
        }
    }

    val config: Config

    suspend fun getAccountInformation(): ConnecteamJsonResponse

    suspend fun getUsers(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getUser(userId: String): ConnecteamJsonResponse

    suspend fun createUsers(users: JsonArray, sendActivation: Boolean? = null): ConnecteamJsonResponse

    suspend fun updateUsers(users: JsonArray, editUserByPhone: Boolean? = null): ConnecteamJsonResponse

    suspend fun deleteUser(userId: String, permanently: Boolean? = null): ConnecteamJsonResponse

    suspend fun promoteUsersToAdmins(payload: JsonObject): ConnecteamJsonResponse

    suspend fun getCustomFieldCategories(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getCustomFields(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createCustomFields(payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateCustomFields(payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteCustomFields(payload: JsonObject): ConnecteamJsonResponse

    suspend fun getCustomFieldOptions(customFieldId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createCustomFieldOption(customFieldId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateCustomFieldOption(customFieldId: String, optionId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteCustomFieldOption(customFieldId: String, optionId: String): ConnecteamJsonResponse

    suspend fun getTaskBoards(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTaskLabels(taskBoardId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTasks(taskBoardId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createTask(taskBoardId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateTask(taskBoardId: String, taskId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteTask(taskBoardId: String, taskId: String): ConnecteamJsonResponse

    suspend fun getSubTasks(taskBoardId: String, taskId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createSubTask(taskBoardId: String, taskId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateSubTask(taskBoardId: String, taskId: String, subTaskId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteSubTask(taskBoardId: String, taskId: String, subTaskId: String): ConnecteamJsonResponse

    suspend fun getSchedulers(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getShifts(schedulerId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getShift(schedulerId: String, shiftId: String): ConnecteamJsonResponse

    suspend fun createShifts(schedulerId: String, shifts: JsonArray, notifyUsers: Boolean? = null): ConnecteamJsonResponse

    suspend fun updateShifts(schedulerId: String, shifts: JsonArray, notifyUsers: Boolean? = null): ConnecteamJsonResponse

    suspend fun deleteShift(schedulerId: String, shiftId: String): ConnecteamJsonResponse

    suspend fun deleteShifts(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getShiftCustomFields(schedulerId: String): ConnecteamJsonResponse

    suspend fun createAutoAssignRequest(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getAutoAssignStatus(schedulerId: String, autoAssignRequestId: String): ConnecteamJsonResponse

    suspend fun getJobs(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getJob(jobId: String): ConnecteamJsonResponse

    suspend fun createJobs(payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateJob(jobId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteJob(jobId: String): ConnecteamJsonResponse

    suspend fun getJobResourceCustomFields(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getUserUnavailabilities(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createScheduleUnavailability(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getScheduleUnavailabilities(schedulerId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun deleteScheduleUnavailability(schedulerId: String, unavailabilityId: String): ConnecteamJsonResponse

    suspend fun getShiftLayers(schedulerId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getShiftLayerValues(schedulerId: String, layerId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTimeClocks(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTimeActivities(timeClockId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTimesheetTotals(timeClockId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getShiftAttachments(timeClockId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getManualBreaks(timeClockId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun clockIn(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun clockOut(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateTimeActivities(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun createTimeActivities(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getGeofences(timeClockId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun createGeofences(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getGeofence(timeClockId: String, fenceId: String): ConnecteamJsonResponse

    suspend fun deleteGeofence(timeClockId: String, fenceId: String): ConnecteamJsonResponse

    suspend fun getDailyNote(noteId: String): ConnecteamJsonResponse

    suspend fun createDailyNote(payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateDailyNote(noteId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteDailyNote(noteId: String): ConnecteamJsonResponse

    suspend fun getConversations(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun sendConversationMessage(conversationId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun sendPrivateMessage(userId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getForms(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getForm(formId: String): ConnecteamJsonResponse

    suspend fun getFormSubmissions(formId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getFormSubmission(formId: String, formSubmissionId: String): ConnecteamJsonResponse

    suspend fun updateFormSubmission(formId: String, formSubmissionId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getDropdownQuestionOptions(formId: String, questionId: String): ConnecteamJsonResponse

    suspend fun getTimeOffPolicyTypes(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getTimeOffBalances(policyTypeId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun updateTimeOffBalance(policyTypeId: String, userId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun assignUserToTimeOffPolicy(timeOffPolicyId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun createTimeOffRequest(payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateTimeOffRequest(requestId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getPayRulePolicies(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun assignUserToPayRulePolicy(payRulePolicyId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getOnboardingPacks(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getOnboardingPackAssignments(packId: String, request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun assignUsersToOnboardingPack(packId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun getWebhooks(request: ConnecteamListRequest = ConnecteamListRequest()): ConnecteamJsonResponse

    suspend fun getWebhook(webhookId: String): ConnecteamJsonResponse

    suspend fun createWebhook(request: ConnecteamWebhookUpsertRequest): ConnecteamJsonResponse = createWebhookRaw(request.asJsonObject())

    suspend fun createWebhookRaw(payload: JsonObject): ConnecteamJsonResponse

    suspend fun updateWebhook(webhookId: String, payload: JsonObject): ConnecteamJsonResponse

    suspend fun deleteWebhook(webhookId: String): ConnecteamJsonResponse

    suspend fun generateUploadUrl(request: ConnecteamGenerateUploadUrlRequest): ConnecteamGeneratedUploadUrl

    suspend fun uploadFileBytes(
        uploadUrl: String,
        bytes: ByteArray,
        contentType: ContentType = ContentType.Application.OctetStream,
    ): ConnecteamPlainResponse

    suspend fun finalizeUpload(fileId: String): ConnecteamJsonResponse

    suspend fun getFileMetadata(fileId: String): ConnecteamJsonResponse

    suspend fun uploadAttachment(
        bytes: ByteArray,
        request: ConnecteamGenerateUploadUrlRequest,
        contentType: ContentType = request.fileTypeHint?.trim()?.takeIf { it.isNotEmpty() }?.let { ContentType.parse(it) }
            ?: ContentType.Application.OctetStream,
    ): ConnecteamUploadedFile {
        val generated = generateUploadUrl(request)
        val uploaded = uploadFileBytes(generated.uploadFileUrl, bytes, contentType)
        val finalized = finalizeUpload(generated.fileId)
        val metadata = getFileMetadata(generated.fileId)
        return ConnecteamUploadedFile(
            fileId = generated.fileId,
            upload = uploaded,
            finalizeResponse = finalized,
            metadata = metadata,
        )
    }
}

class KtorConnecteamApi(
    private val httpClient: HttpClient,
    override val config: ConnecteamApi.Config,
) : ConnecteamApi {
    init {
        check(runCatching { httpClient.pluginOrNull(HttpTimeout) }.getOrNull() != null) {
            "HttpTimeout plugin must be installed on the provided HttpClient for per-request timeouts to work."
        }
    }

    override suspend fun getAccountInformation(): ConnecteamJsonResponse =
        getJson("/me", "GET /me")

    override suspend fun getUsers(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/users/v1/users", "GET /users/v1/users", request = request)

    override suspend fun getUser(userId: String): ConnecteamJsonResponse {
        require(userId.isNotBlank()) { "userId must not be blank" }
        return getJson("/users/v1/users/${userId.trim()}", "GET /users/v1/users/{userId}")
    }

    override suspend fun createUsers(users: JsonArray, sendActivation: Boolean?): ConnecteamJsonResponse =
        writeJson(
            path = "/users/v1/users",
            endpoint = "POST /users/v1/users",
            method = ConnecteamMethod.POST,
            payload = users,
            extraParameters =
                mapOfNotNull(
                    "sendActivation" to sendActivation?.toString(),
                ),
        )

    override suspend fun updateUsers(users: JsonArray, editUserByPhone: Boolean?): ConnecteamJsonResponse =
        writeJson(
            path = "/users/v1/users",
            endpoint = "PUT /users/v1/users",
            method = ConnecteamMethod.PUT,
            payload = users,
            extraParameters =
                mapOfNotNull(
                    "editUserByPhone" to editUserByPhone?.toString(),
                ),
        )

    override suspend fun deleteUser(userId: String, permanently: Boolean?): ConnecteamJsonResponse {
        require(userId.isNotBlank()) { "userId must not be blank" }
        return deleteJson(
            path = "/users/v1/users/${userId.trim()}",
            endpoint = "DELETE /users/v1/users/{userId}",
            extraParameters = mapOfNotNull("permanently" to permanently?.toString()),
        )
    }

    override suspend fun promoteUsersToAdmins(payload: JsonObject): ConnecteamJsonResponse =
        writeJson(
            path = "/users/v1/admins",
            endpoint = "POST /users/v1/admins",
            method = ConnecteamMethod.POST,
            payload = payload,
        )

    override suspend fun getCustomFieldCategories(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/users/v1/custom-field-categories", "GET /users/v1/custom-field-categories", request = request)

    override suspend fun getCustomFields(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/users/v1/custom-fields", "GET /users/v1/custom-fields", request = request)

    override suspend fun createCustomFields(payload: JsonObject): ConnecteamJsonResponse =
        writeJson("/users/v1/custom-fields", "POST /users/v1/custom-fields", ConnecteamMethod.POST, payload)

    override suspend fun updateCustomFields(payload: JsonObject): ConnecteamJsonResponse =
        writeJson("/users/v1/custom-fields", "PUT /users/v1/custom-fields", ConnecteamMethod.PUT, payload)

    override suspend fun deleteCustomFields(payload: JsonObject): ConnecteamJsonResponse =
        writeJson("/users/v1/custom-fields", "DELETE /users/v1/custom-fields", ConnecteamMethod.DELETE_WITH_BODY, payload)

    override suspend fun getCustomFieldOptions(
        customFieldId: String,
        request: ConnecteamListRequest,
    ): ConnecteamJsonResponse {
        require(customFieldId.isNotBlank()) { "customFieldId must not be blank" }
        return getJson(
            "/users/v1/custom-fields/${customFieldId.trim()}/options",
            "GET /users/v1/custom-fields/{customFieldId}/options",
            request = request,
        )
    }

    override suspend fun createCustomFieldOption(customFieldId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(customFieldId.isNotBlank()) { "customFieldId must not be blank" }
        return writeJson(
            "/users/v1/custom-fields/${customFieldId.trim()}/options",
            "POST /users/v1/custom-fields/{customFieldId}/options",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun updateCustomFieldOption(customFieldId: String, optionId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(customFieldId.isNotBlank()) { "customFieldId must not be blank" }
        require(optionId.isNotBlank()) { "optionId must not be blank" }
        return writeJson(
            "/users/v1/custom-fields/${customFieldId.trim()}/options/${optionId.trim()}",
            "PUT /users/v1/custom-fields/{customFieldId}/options/{optionId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun deleteCustomFieldOption(customFieldId: String, optionId: String): ConnecteamJsonResponse {
        require(customFieldId.isNotBlank()) { "customFieldId must not be blank" }
        require(optionId.isNotBlank()) { "optionId must not be blank" }
        return deleteJson(
            "/users/v1/custom-fields/${customFieldId.trim()}/options/${optionId.trim()}",
            "DELETE /users/v1/custom-fields/{customFieldId}/options/{optionId}",
        )
    }

    override suspend fun getTaskBoards(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/tasks/v1/taskboards", "GET /tasks/v1/taskboards", request = request)

    override suspend fun getTaskLabels(taskBoardId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        return getJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/labels",
            "GET /tasks/v1/taskboards/{taskBoardId}/labels",
            request = request,
        )
    }

    override suspend fun getTasks(taskBoardId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        return getJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks",
            "GET /tasks/v1/taskboards/{taskBoardId}/tasks",
            request = request,
        )
    }

    override suspend fun createTask(taskBoardId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        return writeJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks",
            "POST /tasks/v1/taskboards/{taskBoardId}/tasks",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun updateTask(taskBoardId: String, taskId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        return writeJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}",
            "PUT /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun deleteTask(taskBoardId: String, taskId: String): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        return deleteJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}",
            "DELETE /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}",
        )
    }

    override suspend fun getSubTasks(taskBoardId: String, taskId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        return getJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}/sub-tasks",
            "GET /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}/sub-tasks",
            request = request,
        )
    }

    override suspend fun createSubTask(taskBoardId: String, taskId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        return writeJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}/sub-tasks",
            "POST /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}/sub-tasks",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun updateSubTask(
        taskBoardId: String,
        taskId: String,
        subTaskId: String,
        payload: JsonObject,
    ): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        require(subTaskId.isNotBlank()) { "subTaskId must not be blank" }
        return writeJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}/sub-tasks/${subTaskId.trim()}",
            "PUT /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}/sub-tasks/{subTaskId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun deleteSubTask(taskBoardId: String, taskId: String, subTaskId: String): ConnecteamJsonResponse {
        require(taskBoardId.isNotBlank()) { "taskBoardId must not be blank" }
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        require(subTaskId.isNotBlank()) { "subTaskId must not be blank" }
        return deleteJson(
            "/tasks/v1/taskboards/${taskBoardId.trim()}/tasks/${taskId.trim()}/sub-tasks/${subTaskId.trim()}",
            "DELETE /tasks/v1/taskboards/{taskBoardId}/tasks/{taskId}/sub-tasks/{subTaskId}",
        )
    }

    override suspend fun getSchedulers(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/scheduler/v1/schedulers", "GET /scheduler/v1/schedulers", request = request)

    override suspend fun getShifts(schedulerId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return getJson("/scheduler/v1/schedulers/${schedulerId.trim()}/shifts", "GET /scheduler/v1/schedulers/{schedulerId}/shifts", request)
    }

    override suspend fun getShift(schedulerId: String, shiftId: String): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        require(shiftId.isNotBlank()) { "shiftId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts/${shiftId.trim()}",
            "GET /scheduler/v1/schedulers/{schedulerId}/shifts/{shiftId}",
        )
    }

    override suspend fun createShifts(schedulerId: String, shifts: JsonArray, notifyUsers: Boolean?): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return writeJson(
            path = "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts",
            endpoint = "POST /scheduler/v1/schedulers/{schedulerId}/shifts",
            method = ConnecteamMethod.POST,
            payload = shifts,
            extraParameters = mapOfNotNull("notifyUsers" to notifyUsers?.toString()),
        )
    }

    override suspend fun updateShifts(schedulerId: String, shifts: JsonArray, notifyUsers: Boolean?): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return writeJson(
            path = "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts",
            endpoint = "PUT /scheduler/v1/schedulers/{schedulerId}/shifts",
            method = ConnecteamMethod.PUT,
            payload = shifts,
            extraParameters = mapOfNotNull("notifyUsers" to notifyUsers?.toString()),
        )
    }

    override suspend fun deleteShift(schedulerId: String, shiftId: String): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        require(shiftId.isNotBlank()) { "shiftId must not be blank" }
        return deleteJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts/${shiftId.trim()}",
            "DELETE /scheduler/v1/schedulers/{schedulerId}/shifts/{shiftId}",
        )
    }

    override suspend fun deleteShifts(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return writeJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts",
            "DELETE /scheduler/v1/schedulers/{schedulerId}/shifts",
            ConnecteamMethod.DELETE_WITH_BODY,
            payload,
        )
    }

    override suspend fun getShiftCustomFields(schedulerId: String): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/custom-fields/shifts",
            "GET /scheduler/v1/schedulers/{schedulerId}/custom-fields/shifts",
        )
    }

    override suspend fun createAutoAssignRequest(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return writeJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts/auto-assign",
            "POST /scheduler/v1/schedulers/{schedulerId}/shifts/auto-assign",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getAutoAssignStatus(schedulerId: String, autoAssignRequestId: String): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        require(autoAssignRequestId.isNotBlank()) { "autoAssignRequestId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shifts/auto-assign/${autoAssignRequestId.trim()}",
            "GET /scheduler/v1/schedulers/{schedulerId}/shifts/auto-assign/{autoAssignRequestId}",
        )
    }

    override suspend fun getJobs(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/jobs/v1/jobs", "GET /jobs/v1/jobs", request = request)

    override suspend fun getJob(jobId: String): ConnecteamJsonResponse {
        require(jobId.isNotBlank()) { "jobId must not be blank" }
        return getJson("/jobs/v1/jobs/${jobId.trim()}", "GET /jobs/v1/jobs/{jobId}")
    }

    override suspend fun createJobs(payload: JsonObject): ConnecteamJsonResponse =
        writeJson("/jobs/v1/jobs", "POST /jobs/v1/jobs", ConnecteamMethod.POST, payload)

    override suspend fun updateJob(jobId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(jobId.isNotBlank()) { "jobId must not be blank" }
        return writeJson("/jobs/v1/jobs/${jobId.trim()}", "PUT /jobs/v1/jobs/{jobId}", ConnecteamMethod.PUT, payload)
    }

    override suspend fun deleteJob(jobId: String): ConnecteamJsonResponse {
        require(jobId.isNotBlank()) { "jobId must not be blank" }
        return deleteJson("/jobs/v1/jobs/${jobId.trim()}", "DELETE /jobs/v1/jobs/{jobId}")
    }

    override suspend fun getJobResourceCustomFields(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/jobs/v1/custom-fields", "GET /jobs/v1/custom-fields", request = request)

    override suspend fun getUserUnavailabilities(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/scheduler/v1/schedulers/user-unavailability", "GET /scheduler/v1/schedulers/user-unavailability", request = request)

    override suspend fun createScheduleUnavailability(schedulerId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return writeJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/unavailability",
            "POST /scheduler/v1/schedulers/{schedulerId}/unavailability",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getScheduleUnavailabilities(schedulerId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/unavailabilities",
            "GET /scheduler/v1/schedulers/{schedulerId}/unavailabilities",
            request = request,
        )
    }

    override suspend fun deleteScheduleUnavailability(schedulerId: String, unavailabilityId: String): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        require(unavailabilityId.isNotBlank()) { "unavailabilityId must not be blank" }
        return deleteJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/unavailabilities/${unavailabilityId.trim()}",
            "DELETE /scheduler/v1/schedulers/{schedulerId}/unavailabilities/{unavailabilityId}",
        )
    }

    override suspend fun getShiftLayers(schedulerId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shift-layers",
            "GET /scheduler/v1/schedulers/{schedulerId}/shift-layers",
            request = request,
        )
    }

    override suspend fun getShiftLayerValues(schedulerId: String, layerId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(schedulerId.isNotBlank()) { "schedulerId must not be blank" }
        require(layerId.isNotBlank()) { "layerId must not be blank" }
        return getJson(
            "/scheduler/v1/schedulers/${schedulerId.trim()}/shift-layers/${layerId.trim()}/values",
            "GET /scheduler/v1/schedulers/{schedulerId}/shift-layers/{layerId}/values",
            request = request,
        )
    }

    override suspend fun getTimeClocks(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/time-clock/v1/time-clocks", "GET /time-clock/v1/time-clocks", request = request)

    override suspend fun getTimeActivities(timeClockId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/time-activities",
            "GET /time-clock/v1/time-clocks/{timeClockId}/time-activities",
            request = request,
        )
    }

    override suspend fun getTimesheetTotals(timeClockId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/timesheet",
            "GET /time-clock/v1/time-clocks/{timeClockId}/timesheet",
            request = request,
        )
    }

    override suspend fun getShiftAttachments(timeClockId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/shift-attachments",
            "GET /time-clock/v1/time-clocks/{timeClockId}/shift-attachments",
            request = request,
        )
    }

    override suspend fun getManualBreaks(timeClockId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/manual-breaks",
            "GET /time-clock/v1/time-clocks/{timeClockId}/manual-breaks",
            request = request,
        )
    }

    override suspend fun clockIn(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return writeJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/clock-in",
            "POST /time-clock/v1/time-clocks/{timeClockId}/clock-in",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun clockOut(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return writeJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/clock-out",
            "POST /time-clock/v1/time-clocks/{timeClockId}/clock-out",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun updateTimeActivities(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return writeJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/time-activities",
            "PUT /time-clock/v1/time-clocks/{timeClockId}/time-activities",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun createTimeActivities(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return writeJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/time-activities",
            "POST /time-clock/v1/time-clocks/{timeClockId}/time-activities",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getGeofences(timeClockId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/geofences",
            "GET /time-clock/v1/time-clocks/{timeClockId}/geofences",
            request = request,
        )
    }

    override suspend fun createGeofences(timeClockId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        return writeJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/geofences",
            "POST /time-clock/v1/time-clocks/{timeClockId}/geofences",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getGeofence(timeClockId: String, fenceId: String): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        require(fenceId.isNotBlank()) { "fenceId must not be blank" }
        return getJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/geofences/${fenceId.trim()}",
            "GET /time-clock/v1/time-clocks/{timeClockId}/geofences/{fenceId}",
        )
    }

    override suspend fun deleteGeofence(timeClockId: String, fenceId: String): ConnecteamJsonResponse {
        require(timeClockId.isNotBlank()) { "timeClockId must not be blank" }
        require(fenceId.isNotBlank()) { "fenceId must not be blank" }
        return deleteJson(
            "/time-clock/v1/time-clocks/${timeClockId.trim()}/geofences/${fenceId.trim()}",
            "DELETE /time-clock/v1/time-clocks/{timeClockId}/geofences/{fenceId}",
        )
    }

    override suspend fun getDailyNote(noteId: String): ConnecteamJsonResponse {
        require(noteId.isNotBlank()) { "noteId must not be blank" }
        return getJson("/daily-info/v1/daily-note/${noteId.trim()}", "GET /daily-info/v1/daily-note/{noteId}")
    }

    override suspend fun createDailyNote(payload: JsonObject): ConnecteamJsonResponse =
        writeJson(
            "/daily-info/v1/daily-notes",
            "POST /daily-info/v1/daily-notes",
            ConnecteamMethod.POST,
            payload,
        )

    override suspend fun updateDailyNote(noteId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(noteId.isNotBlank()) { "noteId must not be blank" }
        return writeJson(
            "/daily-info/v1/daily-note/${noteId.trim()}",
            "PUT /daily-info/v1/daily-note/{noteId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun deleteDailyNote(noteId: String): ConnecteamJsonResponse {
        require(noteId.isNotBlank()) { "noteId must not be blank" }
        return deleteJson(
            "/daily-info/v1/daily-note/${noteId.trim()}",
            "DELETE /daily-info/v1/daily-note/{noteId}",
        )
    }

    override suspend fun getConversations(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/chat/v1/conversations", "GET /chat/v1/conversations", request = request)

    override suspend fun sendConversationMessage(conversationId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(conversationId.isNotBlank()) { "conversationId must not be blank" }
        return writeJson(
            "/chat/v1/conversations/${conversationId.trim()}/message",
            "POST /chat/v1/conversations/{conversationId}/message",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun sendPrivateMessage(userId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(userId.isNotBlank()) { "userId must not be blank" }
        return writeJson(
            "/chat/v1/conversations/privateMessage/${userId.trim()}",
            "POST /chat/v1/conversations/privateMessage/{userId}",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getForms(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/forms/v1/forms", "GET /forms/v1/forms", request = request)

    override suspend fun getForm(formId: String): ConnecteamJsonResponse {
        require(formId.isNotBlank()) { "formId must not be blank" }
        return getJson("/forms/v1/forms/${formId.trim()}", "GET /forms/v1/forms/{formId}")
    }

    override suspend fun getFormSubmissions(formId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(formId.isNotBlank()) { "formId must not be blank" }
        return getJson(
            "/forms/v1/forms/${formId.trim()}/form-submissions",
            "GET /forms/v1/forms/{formId}/form-submissions",
            request = request,
        )
    }

    override suspend fun getFormSubmission(formId: String, formSubmissionId: String): ConnecteamJsonResponse {
        require(formId.isNotBlank()) { "formId must not be blank" }
        require(formSubmissionId.isNotBlank()) { "formSubmissionId must not be blank" }
        return getJson(
            "/forms/v1/forms/${formId.trim()}/form-submissions/${formSubmissionId.trim()}",
            "GET /forms/v1/forms/{formId}/form-submissions/{formSubmissionId}",
        )
    }

    override suspend fun updateFormSubmission(formId: String, formSubmissionId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(formId.isNotBlank()) { "formId must not be blank" }
        require(formSubmissionId.isNotBlank()) { "formSubmissionId must not be blank" }
        return writeJson(
            "/forms/v1/forms/${formId.trim()}/form-submissions/${formSubmissionId.trim()}",
            "PUT /forms/v1/forms/{formId}/form-submissions/{formSubmissionId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun getDropdownQuestionOptions(formId: String, questionId: String): ConnecteamJsonResponse {
        require(formId.isNotBlank()) { "formId must not be blank" }
        require(questionId.isNotBlank()) { "questionId must not be blank" }
        return getJson(
            "/forms/v1/forms/${formId.trim()}/questions/${questionId.trim()}",
            "GET /forms/v1/forms/{formId}/questions/{questionId}",
        )
    }

    override suspend fun getTimeOffPolicyTypes(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/time-off/v1/policy-types", "GET /time-off/v1/policy-types", request = request)

    override suspend fun getTimeOffBalances(policyTypeId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(policyTypeId.isNotBlank()) { "policyTypeId must not be blank" }
        return getJson(
            "/time-off/v1/policy-types/${policyTypeId.trim()}/balances",
            "GET /time-off/v1/policy-types/{policyTypeId}/balances",
            request = request,
        )
    }

    override suspend fun updateTimeOffBalance(policyTypeId: String, userId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(policyTypeId.isNotBlank()) { "policyTypeId must not be blank" }
        require(userId.isNotBlank()) { "userId must not be blank" }
        return writeJson(
            "/time-off/v1/policy-types/${policyTypeId.trim()}/balances/${userId.trim()}",
            "PUT /time-off/v1/policy-types/{policyTypeId}/balances/{userId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun assignUserToTimeOffPolicy(timeOffPolicyId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(timeOffPolicyId.isNotBlank()) { "timeOffPolicyId must not be blank" }
        return writeJson(
            "/time-off/v1/time-off-policies/${timeOffPolicyId.trim()}/assignments",
            "PUT /time-off/v1/time-off-policies/{timeOffPolicyId}/assignments",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun createTimeOffRequest(payload: JsonObject): ConnecteamJsonResponse =
        writeJson(
            "/time-off/v1/requests",
            "POST /time-off/v1/requests",
            ConnecteamMethod.POST,
            payload,
        )

    override suspend fun updateTimeOffRequest(requestId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        return writeJson(
            "/time-off/v1/requests/${requestId.trim()}",
            "PUT /time-off/v1/requests/{requestId}",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun getPayRulePolicies(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/company-policies/v1/pay-rule-policies", "GET /company-policies/v1/pay-rule-policies", request = request)

    override suspend fun assignUserToPayRulePolicy(payRulePolicyId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(payRulePolicyId.isNotBlank()) { "payRulePolicyId must not be blank" }
        return writeJson(
            "/company-policies/v1/pay-rule-policies/${payRulePolicyId.trim()}/assignments",
            "PUT /company-policies/v1/pay-rule-policies/{payRulePolicyId}/assignments",
            ConnecteamMethod.PUT,
            payload,
        )
    }

    override suspend fun getOnboardingPacks(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/onboarding/v1/packs", "GET /onboarding/v1/packs", request = request)

    override suspend fun getOnboardingPackAssignments(packId: String, request: ConnecteamListRequest): ConnecteamJsonResponse {
        require(packId.isNotBlank()) { "packId must not be blank" }
        return getJson(
            "/onboarding/v1/packs/${packId.trim()}/assignments",
            "GET /onboarding/v1/packs/{packId}/assignments",
            request = request,
        )
    }

    override suspend fun assignUsersToOnboardingPack(packId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(packId.isNotBlank()) { "packId must not be blank" }
        return writeJson(
            "/onboarding/v1/packs/${packId.trim()}/assignments",
            "POST /onboarding/v1/packs/{packId}/assignments",
            ConnecteamMethod.POST,
            payload,
        )
    }

    override suspend fun getWebhooks(request: ConnecteamListRequest): ConnecteamJsonResponse =
        getJson("/settings/v1/webhooks", "GET /settings/v1/webhooks", request = request)

    override suspend fun getWebhook(webhookId: String): ConnecteamJsonResponse {
        require(webhookId.isNotBlank()) { "webhookId must not be blank" }
        return getJson("/settings/v1/webhooks/${webhookId.trim()}", "GET /settings/v1/webhooks/{webhookId}")
    }

    override suspend fun createWebhookRaw(payload: JsonObject): ConnecteamJsonResponse =
        writeJson("/settings/v1/webhooks", "POST /settings/v1/webhooks", ConnecteamMethod.POST, payload)

    override suspend fun updateWebhook(webhookId: String, payload: JsonObject): ConnecteamJsonResponse {
        require(webhookId.isNotBlank()) { "webhookId must not be blank" }
        return writeJson("/settings/v1/webhooks/${webhookId.trim()}", "PUT /settings/v1/webhooks/{webhookId}", ConnecteamMethod.PUT, payload)
    }

    override suspend fun deleteWebhook(webhookId: String): ConnecteamJsonResponse {
        require(webhookId.isNotBlank()) { "webhookId must not be blank" }
        return deleteJson("/settings/v1/webhooks/${webhookId.trim()}", "DELETE /settings/v1/webhooks/{webhookId}")
    }

    override suspend fun generateUploadUrl(request: ConnecteamGenerateUploadUrlRequest): ConnecteamGeneratedUploadUrl {
        val response =
            writeJson(
                "/attachments/v1/files/generate-upload-url",
                "POST /attachments/v1/files/generate-upload-url",
                ConnecteamMethod.POST,
                request.asJsonObject(),
            )
        val data = response.body.jsonObject["data"]?.jsonObject
        val fileId =
            data?.get("fileId")?.stringContentOrNull()
                ?: throw ConnecteamApiError.Parse(response.url, response.body.toString().safeBodySample(), IllegalStateException("Missing data.fileId"))
        val uploadFileUrl =
            data["uploadFileUrl"]?.stringContentOrNull()
                ?: throw ConnecteamApiError.Parse(response.url, response.body.toString().safeBodySample(), IllegalStateException("Missing data.uploadFileUrl"))
        return ConnecteamGeneratedUploadUrl(
            requestId = response.requestIdOrNull(),
            fileId = fileId,
            uploadFileUrl = uploadFileUrl,
            rawResponse = response,
        )
    }

    override suspend fun uploadFileBytes(
        uploadUrl: String,
        bytes: ByteArray,
        contentType: ContentType,
    ): ConnecteamPlainResponse {
        require(uploadUrl.isNotBlank()) { "uploadUrl must not be blank" }
        require(bytes.isNotEmpty()) { "bytes must not be empty" }
        return executePlainRequest(
            endpoint = "PUT upload-file",
            url = uploadUrl.trim(),
            authHeader = null,
        ) {
            httpClient.put(uploadUrl.trim()) {
                expectSuccess = false
                applyCommonRequest(authHeader = null, acceptJson = false)
                contentType(contentType)
                setBody(bytes)
            }
        }
    }

    override suspend fun finalizeUpload(fileId: String): ConnecteamJsonResponse {
        require(fileId.isNotBlank()) { "fileId must not be blank" }
        return writeJson(
            "/attachments/v1/files/complete-upload/${fileId.trim()}",
            "PUT /attachments/v1/files/complete-upload/{fileId}",
            ConnecteamMethod.PUT,
            payload = null,
        )
    }

    override suspend fun getFileMetadata(fileId: String): ConnecteamJsonResponse {
        require(fileId.isNotBlank()) { "fileId must not be blank" }
        return getJson("/attachments/v1/files/${fileId.trim()}", "GET /attachments/v1/files/{fileId}")
    }

    private suspend fun getJson(
        path: String,
        endpoint: String,
        request: ConnecteamListRequest = ConnecteamListRequest(),
    ): ConnecteamJsonResponse {
        val authHeader = resolveAuthHeader()
        val url = absoluteUrl(path)
        return executeJsonRequest(endpoint, url, authHeader) {
            httpClient.get(url) {
                expectSuccess = false
                applyCommonRequest(authHeader = authHeader)
                applyListRequestParameters(request)
            }
        }
    }

    private suspend fun deleteJson(
        path: String,
        endpoint: String,
        extraParameters: Map<String, String> = emptyMap(),
    ): ConnecteamJsonResponse {
        val authHeader = resolveAuthHeader()
        val url = absoluteUrl(path)
        return executeJsonRequest(endpoint, url, authHeader) {
            httpClient.delete(url) {
                expectSuccess = false
                applyCommonRequest(authHeader = authHeader)
                extraParameters.forEach { (name, value) -> parameter(name, value) }
            }
        }
    }

    private suspend fun writeJson(
        path: String,
        endpoint: String,
        method: ConnecteamMethod,
        payload: JsonElement?,
        extraParameters: Map<String, String> = emptyMap(),
    ): ConnecteamJsonResponse {
        val authHeader = resolveAuthHeader()
        val url = absoluteUrl(path)
        return executeJsonRequest(endpoint, url, authHeader) {
            when (method) {
                ConnecteamMethod.POST ->
                    httpClient.post(url) {
                        expectSuccess = false
                        applyCommonRequest(authHeader = authHeader)
                        extraParameters.forEach { (name, value) -> parameter(name, value) }
                        payload?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it.toString())
                        }
                    }
                ConnecteamMethod.PUT ->
                    httpClient.put(url) {
                        expectSuccess = false
                        applyCommonRequest(authHeader = authHeader)
                        extraParameters.forEach { (name, value) -> parameter(name, value) }
                        payload?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it.toString())
                        }
                    }
                ConnecteamMethod.DELETE_WITH_BODY ->
                    httpClient.delete(url) {
                        expectSuccess = false
                        applyCommonRequest(authHeader = authHeader)
                        extraParameters.forEach { (name, value) -> parameter(name, value) }
                        payload?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it.toString())
                        }
                    }
            }
        }
    }

    private suspend fun resolveAuthHeader(): Pair<String, String> =
        when (val auth = config.auth) {
            is ConnecteamAuth.ApiKey -> "X-API-KEY" to auth.value.trim()
            is ConnecteamAuth.BearerToken -> HttpHeaders.Authorization to "Bearer ${auth.value.trim()}"
            is ConnecteamAuth.BearerTokenProvider -> HttpHeaders.Authorization to "Bearer ${auth.value().trim()}"
        }

    private suspend fun executeJsonRequest(
        endpoint: String,
        url: String,
        authHeader: Pair<String, String>?,
        requestFactory: suspend () -> HttpResponse,
    ): ConnecteamJsonResponse {
        val execute =
            suspend {
                val start = TimeSource.Monotonic.markNow()
                val response =
                    try {
                        requestFactory()
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = ConnecteamApiError.Network(url, t)
                        emitTrace(config.onRequestTrace, endpoint, url, null, start.elapsedNow(), null, error)
                        throw error
                    }

                val duration = start.elapsedNow()
                val bodyText = response.readBodyAsText(url)
                val error = response.toConnecteamError(url, bodyText)
                if (error != null) {
                    emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, error)
                    throw error
                }

                val body =
                    try {
                        if (bodyText.isBlank()) {
                            JsonObject(emptyMap())
                        } else {
                            ConnecteamJson.parseToJsonElement(bodyText)
                        }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val parseError = ConnecteamApiError.Parse(url, bodyText.safeBodySample(), t)
                        emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, parseError)
                        throw parseError
                    }

                val result =
                    ConnecteamJsonResponse(
                        url = url,
                        status = response.status.value,
                        contentType = response.headers[HttpHeaders.ContentType],
                        headers = response.headers.asSingleValueMap(),
                        body = body,
                        duration = duration,
                    )
                emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, null)
                result
            }

        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }

    private suspend fun executePlainRequest(
        endpoint: String,
        url: String,
        authHeader: Pair<String, String>?,
        requestFactory: suspend () -> HttpResponse,
    ): ConnecteamPlainResponse {
        val execute =
            suspend {
                val start = TimeSource.Monotonic.markNow()
                val response =
                    try {
                        requestFactory()
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = ConnecteamApiError.Network(url, t)
                        emitTrace(config.onRequestTrace, endpoint, url, null, start.elapsedNow(), null, error)
                        throw error
                    }

                val duration = start.elapsedNow()
                val bodyText = response.readBodyAsText(url)
                if (!response.status.isSuccess()) {
                    val error = response.toConnecteamError(url, bodyText) ?: ConnecteamApiError.Http(url, response.status.value, null, bodyText.safeBodySample())
                    emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, error)
                    throw error
                }

                val result =
                    ConnecteamPlainResponse(
                        url = url,
                        status = response.status.value,
                        contentType = response.headers[HttpHeaders.ContentType],
                        headers = response.headers.asSingleValueMap(),
                        bodyText = bodyText,
                        duration = duration,
                    )
                emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, null)
                result
            }

        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }

    private fun absoluteUrl(path: String): String =
        "${config.baseUrl.trim().trimEnd('/')}/${path.normalizedConnecteamPath()}"

    private fun HttpRequestBuilder.applyCommonRequest(
        authHeader: Pair<String, String>?,
        acceptJson: Boolean = true,
    ) {
        applyEtiquette(config.etiquette)
        applyTimeouts(config.timeouts)
        if (acceptJson) {
            accept(ContentType.Application.Json)
        }
        authHeader?.let { (name, value) -> header(name, value) }
    }

    private fun HttpRequestBuilder.applyListRequestParameters(request: ConnecteamListRequest) {
        request.page.limit?.let { parameter("limit", it) }
        request.page.offset?.let { parameter("offset", it) }
        request.extraParameters.forEach { (name, values) ->
            values.forEach { value -> parameter(name, value) }
        }
    }
}

private enum class ConnecteamMethod {
    POST,
    PUT,
    DELETE_WITH_BODY,
}

private suspend fun HttpResponse.readBodyAsText(url: String): String =
    try {
        body<String>()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        throw ConnecteamApiError.Network(url, t)
    }

private fun HttpResponse.toConnecteamError(
    url: String,
    bodyText: String,
): ConnecteamApiError? {
    if (status.isSuccess()) return null
    val detail = bodyText.extractConnecteamErrorDetail()
    return when (status.value) {
        401, 403 -> ConnecteamApiError.Unauthorized(url, status.value, detail, bodyText.safeBodySample())
        429 -> ConnecteamApiError.RateLimit(url, headers[HttpHeaders.RetryAfter], detail, bodyText.safeBodySample())
        else -> ConnecteamApiError.Http(url, status.value, detail, bodyText.safeBodySample())
    }
}

private fun String.extractConnecteamErrorDetail(): String? =
    runCatching { ConnecteamJson.parseToJsonElement(this) }
        .getOrNull()
        ?.jsonObject
        ?.let { body ->
            body["detail"]?.singleLineSummary()
                ?: body["message"]?.singleLineSummary()
                ?: body["error"]?.singleLineSummary()
                ?: body["details"]?.jsonObject?.get("error_message")?.singleLineSummary()
        }

private fun JsonElement.singleLineSummary(): String? =
    when (this) {
        is JsonPrimitive -> contentOrNull
        is JsonObject -> toString()
        is JsonArray -> toString()
    }?.trim()?.takeIf { it.isNotEmpty() }

private fun String.normalizedConnecteamPath(): String = trim().trim('/').ifEmpty { error("path must not be blank") }

private fun io.ktor.http.Headers.asSingleValueMap(): Map<String, String> =
    names().associateWith { name -> getAll(name)?.joinToString(", ").orEmpty() }

private fun String.safeBodySample(maxLen: Int = 512): String = take(maxLen)

private fun String?.withBodySuffix(): String =
    this?.takeIf { it.isNotBlank() }?.let { ", body sample: ${it.take(256)}" }.orEmpty()

private fun String?.withDetailSuffix(): String =
    this?.takeIf { it.isNotBlank() }?.let { ": ${it.take(256)}" }.orEmpty()

private fun emitTrace(
    callback: ((ConnecteamRequestTrace) -> Unit)?,
    endpoint: String,
    url: String,
    status: Int?,
    duration: Duration?,
    responseBody: String?,
    error: ConnecteamApiError?,
) {
    runCatching {
        callback?.invoke(
            ConnecteamRequestTrace(
                endpoint = endpoint,
                url = url,
                status = status,
                duration = duration,
                responseBody = responseBody,
                error = error,
            ),
        )
    }
}

private fun connecteamBasicAuth(clientId: String, clientSecret: String): String {
    val raw = "${clientId.trim()}:${clientSecret.trim()}".encodeToByteArray()
    return "Basic ${Base64.Default.encode(raw)}"
}

private fun mapOfNotNull(vararg entries: Pair<String, String?>): Map<String, String> =
    buildMap {
        entries.forEach { (key, value) ->
            value?.let { put(key, it) }
        }
    }

private fun JsonElement.stringContentOrNull(): String? =
    (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
