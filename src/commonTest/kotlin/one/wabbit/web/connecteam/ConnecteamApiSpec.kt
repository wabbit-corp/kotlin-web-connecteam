package one.wabbit.web.connecteam

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConnecteamApiSpec {
    @Test
    fun `client credentials token provider posts basic auth form request and caches token`() = runTest {
        var calls = 0
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                calls += 1
                respondJson("""{"access_token":"oauth-token","token_type":"Bearer","expires_in":86400}""")
            }

        val provider =
            ConnecteamClientCredentialsTokenProvider(
                client,
                ConnecteamClientCredentialsTokenProviderConfig(
                    clientId = "client-id",
                    clientSecret = "client-secret",
                    retryPolicy = null,
                ),
            )

        assertEquals("oauth-token", provider.getAccessToken())
        assertEquals("oauth-token", provider.getAccessToken())
        assertEquals(1, calls)
        assertEquals(HttpMethod.Post, capturedRequest.method)
        assertEquals("/oauth/v1/token", capturedRequest.url.encodedPath)
        assertEquals("Basic Y2xpZW50LWlkOmNsaWVudC1zZWNyZXQ=", capturedRequest.headers[HttpHeaders.Authorization])
        assertContains(capturedRequest.bodyText(), "grant_type=client_credentials")
    }

    @Test
    fun `account and user endpoints send api key headers and pagination parameters`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/me" -> respondJson("""{"accountId":7,"companyName":"Connecteam Test"}""")
                    "/users/v1/users" -> respondJson("""{"paging":{"offset":10},"data":[{"id":1},{"id":2}]}""")
                    "/users/v1/users/42" -> respondJson("""{"id":42,"firstName":"Ava"}""")
                    "/users/v1/custom-field-categories" -> respondJson("""{"data":[{"id":5,"name":"Profile"}]}""")
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        val me = api.getAccountInformation()
        val users =
            api.getUsers(
                ConnecteamListRequest(
                    page = ConnecteamPageRequest(limit = 50, offset = 10),
                    extraParameters = mapOf("userIds" to listOf("10", "11")),
                ),
            )
        val user = api.getUser("42")
        val categories = api.getCustomFieldCategories()

        assertEquals("Connecteam Test", me.body.jsonObject["companyName"]?.jsonPrimitive?.content)
        assertEquals(10, users.pagingOffsetOrNull())
        assertEquals("Ava", user.body.jsonObject["firstName"]?.jsonPrimitive?.content)
        assertEquals("Profile", categories.body.jsonObject["data"]?.jsonArray?.first()?.jsonObject?.get("name")?.jsonPrimitive?.content)

        seenRequests.forEach { request ->
            assertEquals("api-key-123", request.headers["X-API-KEY"])
        }
        assertEquals("50", seenRequests[1].url.parameters["limit"])
        assertEquals("10", seenRequests[1].url.parameters["offset"])
        assertEquals(listOf("10", "11"), seenRequests[1].url.parameters.getAll("userIds"))
    }

    @Test
    fun `scheduler and time clock helpers shape requests correctly`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/scheduler/v1/schedulers" -> respondJson("""{"data":[{"id":1,"name":"Main"}]}""")
                    "/scheduler/v1/schedulers/7/shifts" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"id":1001}]}""")
                            HttpMethod.Post -> respondJson("""{"created":2}""")
                            HttpMethod.Put -> respondJson("""{"updated":2}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":2}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/scheduler/v1/schedulers/7/shifts/1001" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"id":1001,"title":"Night Shift"}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":1}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/scheduler/v1/schedulers/7/custom-fields/shifts" -> respondJson("""{"data":[{"id":"cf1"}]}""")
                    "/scheduler/v1/schedulers/7/shifts/auto-assign" -> respondJson("""{"requestId":"auto-77"}""")
                    "/scheduler/v1/schedulers/7/shifts/auto-assign/auto-77" -> respondJson("""{"status":"COMPLETED"}""")
                    "/jobs/v1/jobs" -> respondJson("""{"data":[{"id":4}]}""")
                    "/time-clock/v1/time-clocks" -> respondJson("""{"data":[{"id":9}]}""")
                    "/time-clock/v1/time-clocks/9/time-activities" -> respondJson("""{"data":[{"id":"ta-1"}]}""")
                    "/time-clock/v1/time-clocks/9/timesheet" -> respondJson("""{"totalHours":40}""")
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.BearerToken("bearer-token"),
                    retryPolicy = null,
                ),
            )

        api.getSchedulers()
        api.getShifts("7", ConnecteamListRequest(page = ConnecteamPageRequest(limit = 25, offset = 5)))
        api.getShift("7", "1001")
        api.createShifts("7", buildJsonArray { add(buildJsonObject { put("title", "Night") }) }, notifyUsers = true)
        api.updateShifts("7", buildJsonArray { add(buildJsonObject { put("id", 1001) }) }, notifyUsers = false)
        api.deleteShift("7", "1001")
        api.deleteShifts("7", buildJsonObject { put("shiftIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("1001")))) })
        api.getShiftCustomFields("7")
        api.createAutoAssignRequest("7", buildJsonObject { put("shiftIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("1001")))) })
        api.getAutoAssignStatus("7", "auto-77")
        api.getJobs()
        api.getTimeClocks()
        api.getTimeActivities("9")
        api.getTimesheetTotals("9")

        assertEquals("Bearer bearer-token", seenRequests.first().headers[HttpHeaders.Authorization])
        assertEquals("25", seenRequests[1].url.parameters["limit"])
        assertEquals("5", seenRequests[1].url.parameters["offset"])
        assertEquals("true", seenRequests[3].url.parameters["notifyUsers"])
        assertEquals("false", seenRequests[4].url.parameters["notifyUsers"])
        assertContains(seenRequests[3].bodyText(), "\"title\":\"Night\"")
        assertContains(seenRequests[6].bodyText(), "\"shiftIds\"")
    }

    @Test
    fun `time off and pay rule policy helpers shape requests correctly`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/time-off/v1/policy-types" -> respondJson("""{"data":[{"id":"pto"}]}""")
                    "/time-off/v1/policy-types/pto/balances" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"userId":42,"balance":12.5}]}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/time-off/v1/policy-types/pto/balances/42" -> respondJson("""{"updated":true}""")
                    "/time-off/v1/time-off-policies/policy-1/assignments" -> respondJson("""{"assigned":1}""")
                    "/time-off/v1/requests" -> respondJson("""{"id":"req-1"}""")
                    "/time-off/v1/requests/req-1" -> respondJson("""{"updated":true}""")
                    "/company-policies/v1/pay-rule-policies" -> respondJson("""{"data":[{"id":"pay-1"}]}""")
                    "/company-policies/v1/pay-rule-policies/pay-1/assignments" -> respondJson("""{"assigned":1}""")
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        api.getTimeOffPolicyTypes(ConnecteamListRequest(page = ConnecteamPageRequest(limit = 20, offset = 5)))
        api.getTimeOffBalances("pto", ConnecteamListRequest(page = ConnecteamPageRequest(limit = 50)))
        api.updateTimeOffBalance("pto", "42", buildJsonObject { put("deltaHours", 8) })
        api.assignUserToTimeOffPolicy("policy-1", buildJsonObject { put("userIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("42")))) })
        api.createTimeOffRequest(
            buildJsonObject {
                put("userId", 42)
                put("policyTypeId", "pto")
            },
        )
        api.updateTimeOffRequest("req-1", buildJsonObject { put("status", "approved") })
        api.getPayRulePolicies()
        api.assignUserToPayRulePolicy("pay-1", buildJsonObject { put("userIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("42")))) })

        assertEquals("20", seenRequests[0].url.parameters["limit"])
        assertEquals("5", seenRequests[0].url.parameters["offset"])
        assertEquals("50", seenRequests[1].url.parameters["limit"])
        assertContains(seenRequests[2].bodyText(), "\"deltaHours\":8")
        assertContains(seenRequests[3].bodyText(), "\"userIds\"")
        assertContains(seenRequests[4].bodyText(), "\"policyTypeId\":\"pto\"")
        assertContains(seenRequests[5].bodyText(), "\"status\":\"approved\"")
        assertContains(seenRequests[7].bodyText(), "\"userIds\"")
    }

    @Test
    fun `tasks forms and onboarding helpers shape requests correctly`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/tasks/v1/taskboards" -> respondJson("""{"data":[{"id":"tb-1"}]}""")
                    "/tasks/v1/taskboards/tb-1/labels" -> respondJson("""{"data":[{"id":"label-1"}]}""")
                    "/tasks/v1/taskboards/tb-1/tasks" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"id":"task-1"}]}""")
                            HttpMethod.Post -> respondJson("""{"id":"task-1"}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/tasks/v1/taskboards/tb-1/tasks/task-1" ->
                        when (request.method) {
                            HttpMethod.Put -> respondJson("""{"updated":true}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/tasks/v1/taskboards/tb-1/tasks/task-1/sub-tasks" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"id":"sub-1"}]}""")
                            HttpMethod.Post -> respondJson("""{"id":"sub-1"}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/tasks/v1/taskboards/tb-1/tasks/task-1/sub-tasks/sub-1" ->
                        when (request.method) {
                            HttpMethod.Put -> respondJson("""{"updated":true}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/forms/v1/forms" -> respondJson("""{"data":[{"id":"form-1"}]}""")
                    "/forms/v1/forms/form-1" -> respondJson("""{"id":"form-1"}""")
                    "/forms/v1/forms/form-1/form-submissions" -> respondJson("""{"data":[{"id":"submission-1"}]}""")
                    "/forms/v1/forms/form-1/form-submissions/submission-1" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"id":"submission-1"}""")
                            HttpMethod.Put -> respondJson("""{"updated":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/forms/v1/forms/form-1/questions/question-1" -> respondJson("""{"id":"question-1","options":[{"id":"opt-1"}]}""")
                    "/onboarding/v1/packs" -> respondJson("""{"data":[{"id":"pack-1"}]}""")
                    "/onboarding/v1/packs/pack-1/assignments" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"userId":42}]}""")
                            HttpMethod.Post -> respondJson("""{"assigned":1}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        api.getTaskBoards(ConnecteamListRequest(page = ConnecteamPageRequest(limit = 10)))
        api.getTaskLabels("tb-1")
        api.getTasks("tb-1", ConnecteamListRequest(page = ConnecteamPageRequest(offset = 20)))
        api.createTask("tb-1", buildJsonObject { put("title", "Inspect site") })
        api.updateTask("tb-1", "task-1", buildJsonObject { put("status", "done") })
        api.deleteTask("tb-1", "task-1")
        api.getSubTasks("tb-1", "task-1")
        api.createSubTask("tb-1", "task-1", buildJsonObject { put("title", "Call crew") })
        api.updateSubTask("tb-1", "task-1", "sub-1", buildJsonObject { put("status", "done") })
        api.deleteSubTask("tb-1", "task-1", "sub-1")

        api.getForms()
        api.getForm("form-1")
        api.getFormSubmissions("form-1")
        api.getFormSubmission("form-1", "submission-1")
        api.updateFormSubmission("form-1", "submission-1", buildJsonObject { put("managerStatus", "approved") })
        api.getDropdownQuestionOptions("form-1", "question-1")

        api.getOnboardingPacks()
        api.getOnboardingPackAssignments("pack-1")
        api.assignUsersToOnboardingPack("pack-1", buildJsonObject { put("userIds", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("42")))) })

        assertEquals("10", seenRequests[0].url.parameters["limit"])
        assertEquals("20", seenRequests[2].url.parameters["offset"])
        assertContains(seenRequests[3].bodyText(), "\"title\":\"Inspect site\"")
        assertContains(seenRequests[4].bodyText(), "\"status\":\"done\"")
        assertContains(seenRequests[7].bodyText(), "\"title\":\"Call crew\"")
        assertContains(seenRequests[8].bodyText(), "\"status\":\"done\"")
        assertContains(seenRequests[14].bodyText(), "\"managerStatus\":\"approved\"")
        assertContains(seenRequests[18].bodyText(), "\"userIds\"")
    }

    @Test
    fun `daily info and chat helpers shape requests correctly`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/daily-info/v1/daily-notes" -> respondJson("""{"id":"note-1"}""")
                    "/daily-info/v1/daily-note/note-1" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"id":"note-1","title":"Morning"}""")
                            HttpMethod.Put -> respondJson("""{"updated":true}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/chat/v1/conversations" -> respondJson("""{"data":[{"id":"conv-1"}]}""")
                    "/chat/v1/conversations/conv-1/message" -> respondJson("""{"messageId":"msg-1"}""")
                    "/chat/v1/conversations/privateMessage/42" -> respondJson("""{"conversationId":"conv-private"}""")
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        api.createDailyNote(buildJsonObject { put("title", "Morning") })
        api.getDailyNote("note-1")
        api.updateDailyNote("note-1", buildJsonObject { put("title", "Morning update") })
        api.deleteDailyNote("note-1")
        api.getConversations(ConnecteamListRequest(page = ConnecteamPageRequest(limit = 25)))
        api.sendConversationMessage("conv-1", buildJsonObject { put("text", "Hello team") })
        api.sendPrivateMessage("42", buildJsonObject { put("text", "Private hello") })

        assertContains(seenRequests[0].bodyText(), "\"title\":\"Morning\"")
        assertEquals("25", seenRequests[4].url.parameters["limit"])
        assertContains(seenRequests[5].bodyText(), "\"text\":\"Hello team\"")
        assertContains(seenRequests[6].bodyText(), "\"text\":\"Private hello\"")
    }

    @Test
    fun `jobs scheduler extras and time clock extras shape requests correctly`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.encodedPath) {
                    "/jobs/v1/jobs" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"id":"job-1"}]}""")
                            HttpMethod.Post -> respondJson("""{"created":1}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/jobs/v1/jobs/job-1" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"id":"job-1"}""")
                            HttpMethod.Put -> respondJson("""{"updated":true}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/jobs/v1/custom-fields" -> respondJson("""{"data":[{"id":"field-1"}]}""")
                    "/scheduler/v1/schedulers/user-unavailability" -> respondJson("""{"data":[{"id":"uu-1"}]}""")
                    "/scheduler/v1/schedulers/7/unavailability" -> respondJson("""{"id":"un-1"}""")
                    "/scheduler/v1/schedulers/7/unavailabilities" -> respondJson("""{"data":[{"id":"un-1"}]}""")
                    "/scheduler/v1/schedulers/7/unavailabilities/un-1" -> respondJson("""{"deleted":true}""")
                    "/scheduler/v1/schedulers/7/shift-layers" -> respondJson("""{"data":[{"id":"layer-1"}]}""")
                    "/scheduler/v1/schedulers/7/shift-layers/layer-1/values" -> respondJson("""{"data":[{"id":"lv-1"}]}""")
                    "/time-clock/v1/time-clocks/9/shift-attachments" -> respondJson("""{"data":[{"id":"att-1"}]}""")
                    "/time-clock/v1/time-clocks/9/manual-breaks" -> respondJson("""{"data":[{"id":"break-1"}]}""")
                    "/time-clock/v1/time-clocks/9/clock-in" -> respondJson("""{"activityId":"a-1"}""")
                    "/time-clock/v1/time-clocks/9/clock-out" -> respondJson("""{"activityId":"a-1"}""")
                    "/time-clock/v1/time-clocks/9/time-activities" ->
                        when (request.method) {
                            HttpMethod.Post -> respondJson("""{"created":1}""")
                            HttpMethod.Put -> respondJson("""{"updated":1}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/time-clock/v1/time-clocks/9/geofences" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"data":[{"id":"geo-1"}]}""")
                            HttpMethod.Post -> respondJson("""{"created":1}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    "/time-clock/v1/time-clocks/9/geofences/geo-1" ->
                        when (request.method) {
                            HttpMethod.Get -> respondJson("""{"id":"geo-1"}""")
                            HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                            else -> error("Unexpected method ${request.method}")
                        }
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        api.getJobs(ConnecteamListRequest(page = ConnecteamPageRequest(limit = 100)))
        api.getJob("job-1")
        api.createJobs(buildJsonObject { put("jobs", JsonArray(listOf(buildJsonObject { put("title", "Install fiber") }))) })
        api.updateJob("job-1", buildJsonObject { put("title", "Install fiber updated") })
        api.deleteJob("job-1")
        api.getJobResourceCustomFields()

        api.getUserUnavailabilities()
        api.createScheduleUnavailability("7", buildJsonObject { put("reason", "Vacation") })
        api.getScheduleUnavailabilities("7")
        api.deleteScheduleUnavailability("7", "un-1")
        api.getShiftLayers("7")
        api.getShiftLayerValues("7", "layer-1")

        api.getShiftAttachments("9")
        api.getManualBreaks("9")
        api.clockIn("9", buildJsonObject { put("userId", 42) })
        api.clockOut("9", buildJsonObject { put("userId", 42) })
        api.createTimeActivities("9", buildJsonObject { put("entries", JsonArray(listOf(buildJsonObject { put("id", "x") }))) })
        api.updateTimeActivities("9", buildJsonObject { put("entries", JsonArray(listOf(buildJsonObject { put("id", "x") }))) })
        api.getGeofences("9")
        api.createGeofences("9", buildJsonObject { put("name", "HQ") })
        api.getGeofence("9", "geo-1")
        api.deleteGeofence("9", "geo-1")

        assertEquals("100", seenRequests[0].url.parameters["limit"])
        assertContains(seenRequests[2].bodyText(), "\"title\":\"Install fiber\"")
        assertContains(seenRequests[3].bodyText(), "\"title\":\"Install fiber updated\"")
        assertContains(seenRequests[7].bodyText(), "\"reason\":\"Vacation\"")
        assertContains(seenRequests[14].bodyText(), "\"userId\":42")
        assertContains(seenRequests[15].bodyText(), "\"userId\":42")
        val geofenceCreateRequest =
            seenRequests.first {
                it.url.encodedPath == "/time-clock/v1/time-clocks/9/geofences" && it.method == HttpMethod.Post
            }
        assertContains(geofenceCreateRequest.bodyText(), "\"name\":\"HQ\"")
    }

    @Test
    fun `webhook and attachment helpers shape requests and complete upload flow`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                when (request.url.host) {
                    "api.connecteam.com" ->
                        when (request.url.encodedPath) {
                            "/settings/v1/webhooks" ->
                                when (request.method) {
                                    HttpMethod.Get -> respondJson("""{"data":[{"id":"wh-1"}]}""")
                                    HttpMethod.Post -> respondJson("""{"id":"wh-1"}""")
                                    else -> error("Unexpected method ${request.method}")
                                }
                            "/settings/v1/webhooks/wh-1" ->
                                when (request.method) {
                                    HttpMethod.Put -> respondJson("""{"id":"wh-1","updated":true}""")
                                    HttpMethod.Delete -> respondJson("""{"deleted":true}""")
                                    HttpMethod.Get -> respondJson("""{"id":"wh-1","name":"Shifts"}""")
                                    else -> error("Unexpected method ${request.method}")
                                }
                            "/attachments/v1/files/generate-upload-url" ->
                                respondJson(
                                    """
                                    {
                                      "requestId": "req-1",
                                      "data": {
                                        "fileId": "file-1",
                                        "uploadFileUrl": "https://uploads.example.com/presigned/file-1"
                                      }
                                    }
                                    """.trimIndent(),
                                )
                            "/attachments/v1/files/complete-upload/file-1" -> respondJson("""{"completed":true}""")
                            "/attachments/v1/files/file-1" -> respondJson("""{"id":"file-1","name":"schedule.csv"}""")
                            else -> error("Unexpected API path ${request.url.encodedPath}")
                        }
                    "uploads.example.com" ->
                        respond(
                            content = "",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ETag, "upload-etag"),
                        )
                    else -> error("Unexpected host ${request.url.host}")
                }
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        api.getWebhooks()
        api.createWebhook(
            ConnecteamWebhookUpsertRequest(
                name = "Shifts",
                url = "https://example.com/connecteam/webhook",
                featureType = "scheduler",
                eventTypes = listOf("shift.created", "shift.updated"),
                secretKey = "secret-1",
            ),
        )
        api.updateWebhook("wh-1", buildJsonObject { put("isDisabled", true) })
        api.getWebhook("wh-1")
        api.deleteWebhook("wh-1")
        val uploaded =
            api.uploadAttachment(
                bytes = "hello-connecteam".encodeToByteArray(),
                request =
                    ConnecteamGenerateUploadUrlRequest(
                        fileName = "schedule.csv",
                        featureType = "scheduler",
                        fileTypeHint = "text/csv",
                    ),
                contentType = ContentType.Text.CSV,
            )

        assertEquals("file-1", uploaded.fileId)
        assertEquals(200, uploaded.upload.status)
        assertEquals("schedule.csv", uploaded.metadata.body.jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("api-key-123", seenRequests[0].headers["X-API-KEY"])
        assertContains(seenRequests[1].bodyText(), "\"featureType\":\"scheduler\"")
        assertContains(seenRequests[1].bodyText(), "\"secretKey\":\"secret-1\"")
        assertEquals(null, seenRequests[6].headers["X-API-KEY"])
        assertContains(seenRequests[6].bodyText(), "hello-connecteam")
    }

    @Test
    fun `http errors map to Connecteam http error with extracted detail`() = runTest {
        val client =
            testClient {
                respondJson("""{"detail":"plan upgrade required"}""", status = HttpStatusCode.PaymentRequired)
            }

        val api =
            KtorConnecteamApi(
                client,
                ConnecteamApi.Config(
                    auth = ConnecteamAuth.ApiKey("api-key-123"),
                    retryPolicy = null,
                ),
            )

        val error =
            assertFailsWith<ConnecteamApiError.Http> {
                api.getAccountInformation()
            }

        assertEquals(402, error.status)
        assertEquals("plan upgrade required", error.detail)
        assertContains(error.message.orEmpty(), "plan upgrade required")
    }
}

private fun testClient(
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): HttpClient =
    HttpClient(MockEngine(handler)) {
        install(HttpTimeout)
    }

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData =
    respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

private suspend fun HttpRequestData.bodyBytes(): ByteArray =
    when (val value = body) {
        is OutgoingContent.ByteArrayContent -> value.bytes()
        is OutgoingContent.ReadChannelContent -> readAll(value.readFrom())
        is OutgoingContent.WriteChannelContent -> {
            val channel = ByteChannel()
            value.writeTo(channel)
            channel.close()
            readAll(channel)
        }
        else -> value.toString().encodeToByteArray()
    }

private suspend fun HttpRequestData.bodyText(): String = bodyBytes().decodeToString()

private suspend fun readAll(channel: ByteReadChannel): ByteArray {
    val buffer = ByteArray(1024)
    val output = ArrayList<Byte>()
    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break
        repeat(read) { index -> output += buffer[index] }
    }
    return output.toByteArray()
}
