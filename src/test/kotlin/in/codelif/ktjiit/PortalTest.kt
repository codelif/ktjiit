package `in`.codelif.ktjiit

import com.sun.net.httpserver.HttpServer
import `in`.codelif.ktjiit.api.Portal
import `in`.codelif.ktjiit.auth.Session
import `in`.codelif.ktjiit.crypto.PortalCipher
import `in`.codelif.ktjiit.http.PortalClock
import `in`.codelif.ktjiit.http.PortalException
import `in`.codelif.ktjiit.http.Transport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import `in`.codelif.ktjiit.model.FeedbackEvent
import `in`.codelif.ktjiit.model.Rating
import `in`.codelif.ktjiit.model.Semester
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/** every v1 call against sanitized real responses, checking payload shape and decoding */
class PortalTest {
    private lateinit var server: HttpServer
    private lateinit var portal: Portal
    private val now = Instant.parse("2026-09-23T15:44:00Z")

    // path -> fixture, plus whether the portal expects the body encrypted
    private val routes = mutableMapOf(
        "/StudentClassAttendance/getstudentInforegistrationforattendence" to ("att_meta" to false),
        "/StudentClassAttendance/getstudentattendancedetail" to ("att_detail_2026ODDSEM" to false),
        "/StudentClassAttendance/getstudentsubjectpersentage" to ("daily_26B16CS315" to false),
        "/reqsubfaculty/getfaculties" to ("faculties" to false),
        "/feedbackformcontroller/getCreadits" to ("credits" to false),
        "/studentcommonsontroller/getsemestercode-withstudentexamevents" to ("exam_sems" to false),
        "/studentcommonsontroller/getstudentexamevents" to ("exam_events" to false),
        "/studentsttattview/getstudent-examschedule" to ("exam_schedule" to false),
        "/studentcommonsontroller/getsemestercode-exammarks" to ("marks_sems" to false),
        "/studentgradecard/getregistrationList" to ("gc_regs" to false),
        "/studentgradecard/getstudentinfo" to ("gc_info" to false),
        "/studentgradecard/showstudentgradecard" to ("gradecard_2026EVESEM" to false),
        "/studentsgpacgpa/getallsemesterdata" to ("sgpa_all" to false),
        "/studentpersinfo/getstudent-personalinformation" to ("personal" to false),
        "/studentbankdetails/getstudentbankinfo" to ("bank" to false),
        "/myhostelallocationdetail/gethostelallocationdetail" to ("hostel" to false),
        "/studentfeeledger/loadfeesummary" to ("fees" to false),
        "/feedbackformcontroller/getFeedbackEvent" to ("fb_events" to false),
        "/studentchoiceprint/getsemestercodelist" to ("choice_sems" to false),
        "/studentchoiceprint/getsubjectpreference" to ("choices" to false),
        "/moocsubjectstatus/getsemestercodelist" to ("mooc_sems" to false),
        "/moocsubjectstatus/getsubjectstatus" to ("mooc_status" to false),
        "/feedbackformcontroller/getGriddataForFeedback" to ("fb_grid" to false),
        "/feedbackformcontroller/getIemQuestion" to ("fb_questions" to false),
        "/feedbackformcontroller/savedatalist" to ("fb_save" to false),
    )
    private val seen = HashMap<String, JsonObject>()
    private val replies = HashMap<String, Pair<Int, String>>()
    private val noData = 417 to """{"status":{"responseStatus":"Failure","errors":["NO DATA FOUND"]}}"""

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api") { ex ->
            val path = ex.requestURI.path.removePrefix("/api")
            val (fixture, encrypted) = routes[path] ?: error("unexpected call $path")
            val body = ex.requestBody.readBytes().decodeToString()
            // the client adopts the real Date header after the first call, so either day's key is fair
            val json = if (encrypted) runCatching { PortalCipher.decrypt(body, now) }.getOrElse { PortalCipher.decrypt(body, Instant.now()) } else body
            seen[path] = Json.parseToJsonElement(json).jsonObject
            val reply = replies[path]
            val out = reply?.second?.toByteArray() ?: javaClass.getResourceAsStream("/responses/$fixture.json")!!.readBytes()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(reply?.first ?: 200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        val session = Session(
            token = "t", username = "TEST NAME", instituteId = "I1", clientId = "JIIT", memberId = "M1", enrollmentNo = "E1",
        )
        portal = Portal(session, Transport("http://127.0.0.1:${server.address.port}/api", PortalClock { now }))
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun attendance() = runBlocking {
        val meta = portal.attendanceMeta()
        assertEquals("5", meta.header!!.semesterNumber)
        assertEquals(4, meta.semesters.size)
        val sem = meta.semesters.first()
        assertEquals("2026ODDSEM", sem.code)

        val detail = portal.attendance(sem, "5")
        assertEquals(12, detail.subjects.size)
        val ic = detail.subjects.first()
        assertEquals("20B13HS311", ic.code)
        assertEquals("INDIAN CONSTITUTION & TRADITIONAL KNOWLEDGE", ic.name)
        assertEquals(63.2, ic.percent)
        assertEquals(listOf("stynumber", "registrationid", "registrationcode", "instituteid").sorted(),
            seen["/StudentClassAttendance/getstudentattendancedetail"]!!.keys.sorted())

        val daily = portal.dailyAttendance(sem, ic)
        assertEquals(7, daily.total)
        val c = daily.classes.first()
        assertEquals(LocalDate.of(2026, 9, 21), c.date)
        assertEquals(LocalTime.of(8, 0), c.start)
        assertEquals(LocalTime.of(9, 50), c.end)
        assertTrue(seen["/StudentClassAttendance/getstudentsubjectpersentage"]!!.containsKey("cmpidkey"))
    }

    @Test
    fun subjects() = runBlocking {
        val s = portal.registeredSubjects(portal.attendanceMeta().semesters.first())
        assertEquals(13, s.rows.size)
        assertTrue(s.rows.first().isAudit)
        assertEquals("M1", seen["/reqsubfaculty/getfaculties"]!!["studentid"].toString().trim('"'))
        val cr = portal.credits()
        assertEquals(160, cr.required)
    }

    @Test
    fun exams() = runBlocking {
        val sems = portal.examSemesters()
        assertEquals("2026ODDSEM", sems.single().code)
        val ev = portal.examEvents(sems.single()).single()
        assertEquals("TEST-1", ev.code)
        assertNotNull(ev.from)
        assertTrue(seen["/studentcommonsontroller/getstudentexamevents"]!!.containsKey("registationid"))

        val (seated, pending) = portal.examSchedule(ev)
        assertEquals(LocalDate.of(2026, 10, 12), seated.day)
        assertEquals(LocalTime.of(15, 30), seated.start)
        assertEquals(LocalTime.of(16, 30), seated.end)
        assertEquals("INDIAN CONSTITUTION & TRADITIONAL KNOWLEDGE", seated.subjectName)
        assertEquals("CR-4" to "B12", seated.room to seated.seat)
        assertTrue(seated.seated)
        // room and seat come out a day before, null until then
        assertEquals("" to "", pending.room to pending.seat)
        assertFalse(pending.seated)
        assertEquals(LocalTime.of(13, 0), pending.start)
    }

    @Test
    fun grades() = runBlocking {
        assertEquals(5, portal.marksSemesters().size)
        assertNotNull(portal.marksSemesters().first().from)
        val program = portal.program()
        assertEquals("CSE", program.branchCode)
        val card = portal.gradeCard(portal.gradeCardSemesters().first(), program)
        assertEquals(12, card.entries.size)
        val results = portal.semesterResults("5")
        assertEquals(4, results.size)
        assertEquals(1, results.first().semester)
        // the semester's own credits, not the running total the plural field carries
        assertEquals(18.5, results[1].earnedCredits)
        assertEquals(41.0, results[1].cumulativeCredits)
    }

    @Test
    fun `default grade semesters remain official only`() = runBlocking {
        val semesters = portal.gradeCardSemesters()
        assertEquals(4, semesters.size)
        assertTrue(semesters.all { it.isGradeCardComplete == true && it.gradeCardSource == "studentgradecard" })
        assertFalse(seen.containsKey("/studentchoiceprint/getsemestercodelist"))
        assertEquals(setOf("instituteid"), seen["/studentgradecard/getregistrationList"]!!.keys)
    }

    @Test
    fun `partial grade semesters merge choice print and official lists without duplicate codes`() = runBlocking {
        val semesters = portal.gradeCardSemesters(includePartial = true)
        assertEquals(listOf("2026ODDSEM", "2026EVESEM", "2025ODDSEM", "2025EVESEM", "2024ODDSEM"),
            semesters.map { it.code })
        val partial = semesters.first()
        assertEquals("REG2026ODD00001", partial.id)
        assertEquals(false, partial.isGradeCardComplete)
        assertEquals("studentchoiceprint", partial.gradeCardSource)

        // choice print uses a different id for the same code; prefer the official registration
        val complete = semesters[1]
        assertEquals("FAKE56068EADB65B", complete.id)
        assertEquals(true, complete.isGradeCardComplete)
        assertEquals("studentgradecard", complete.gradeCardSource)
        assertTrue(semesters.drop(1).all { it.isGradeCardComplete == true })
        assertTrue(seen["/studentchoiceprint/getsemestercodelist"]!!.isEmpty())
    }

    @Test
    fun `partial semester discovery also matches ids and removes repeated choices`() = runBlocking {
        replies["/studentchoiceprint/getsemestercodelist"] = 200 to """
            {"status":{"responseStatus":"Success"},"response":{"registrationcodelist":[
                {"registrationid":"FAKE56068EADB65B","registrationcode":"ALIAS"},
                {"registrationid":"PARTIAL","registrationcode":"2026ODDSEM"},
                {"registrationid":"PARTIAL","registrationcode":"2026ODDSEM"}
            ]}}
        """.trimIndent()
        val semesters = portal.gradeCardSemesters(includePartial = true)
        assertEquals(5, semesters.size)
        assertEquals("2026EVESEM", semesters.first().code)
        assertEquals(true, semesters.first().isGradeCardComplete)
        assertEquals("PARTIAL", semesters[1].id)
        assertEquals(false, semesters[1].isGradeCardComplete)
    }

    @Test
    fun `partial semesters are discoverable before any official cards exist`() = runBlocking {
        replies["/studentgradecard/getregistrationList"] = noData
        val semesters = portal.gradeCardSemesters(includePartial = true)
        assertEquals(listOf("2026ODDSEM", "2026EVESEM"), semesters.map { it.code })
        assertTrue(semesters.all { it.isGradeCardComplete == false && it.gradeCardSource == "studentchoiceprint" })
    }

    @Test
    fun `no choice semesters still returns official grade cards`() = runBlocking {
        replies["/studentchoiceprint/getsemestercodelist"] = noData
        val semesters = portal.gradeCardSemesters(includePartial = true)
        assertEquals(4, semesters.size)
        assertTrue(semesters.all { it.isGradeCardComplete == true })
    }

    @Test
    fun `no semesters returns an empty grade card list`() = runBlocking {
        replies["/studentgradecard/getregistrationList"] = noData
        assertTrue(portal.gradeCardSemesters().isEmpty())
        assertFalse(seen.containsKey("/studentchoiceprint/getsemestercodelist"))
        replies["/studentchoiceprint/getsemestercodelist"] = noData
        assertTrue(portal.gradeCardSemesters(includePartial = true).isEmpty())
    }

    @Test
    fun `partial grade card uses the normal endpoint and automatically resolves the program`() = runBlocking {
        routes["/studentgradecard/showstudentgradecard"] = "gradecard_partial" to false
        val semester = portal.gradeCardSemesters(includePartial = true).first()
        val card = portal.gradeCard(semester)
        val grade = card.entries.single()
        assertEquals("26B12CS315", grade.code)
        assertEquals("FUNDAMENTALS OF IOT ANALYTICS", grade.name)
        assertEquals("A+", grade.grade)
        assertEquals(10.0, grade.gradePoint)
        assertEquals(2.0, grade.credits)
        assertEquals(2.0, grade.earned)
        assertEquals(20.0, grade.points)
        assertEquals(5, grade.semester)
        assertEquals(false, semester.isGradeCardComplete)
        val body = seen["/studentgradecard/showstudentgradecard"]!!
        assertEquals(setOf("instituteid", "registrationid", "branchid", "programid"), body.keys)
        assertEquals("I1", body["instituteid"]!!.jsonPrimitive.content)
        assertEquals(semester.id, body["registrationid"]!!.jsonPrimitive.content)
        val program = portal.program()
        assertEquals(program.branchId, body["branchid"]!!.jsonPrimitive.content)
        assertEquals(program.programId, body["programid"]!!.jsonPrimitive.content)
    }

    @Test
    fun `explicit program can be reused for partial grade cards`() = runBlocking {
        routes["/studentgradecard/showstudentgradecard"] = "gradecard_partial" to false
        val semester = portal.gradeCardSemesters(includePartial = true).first()
        val program = portal.program()
        seen.clear()
        assertEquals("A+", portal.gradeCard(semester, program).entries.single().grade)
        assertEquals(setOf("/studentgradecard/showstudentgradecard"), seen.keys)
    }

    @Test
    fun `partial candidate with no grades returns an empty card without changing completeness`() = runBlocking {
        val semester = portal.gradeCardSemesters(includePartial = true).first()
        val program = portal.program()
        replies["/studentgradecard/showstudentgradecard"] = noData
        assertTrue(portal.gradeCard(semester, program).entries.isEmpty())
        replies["/studentgradecard/showstudentgradecard"] = 200 to """
            {"status":{"responseStatus":"Success"},"response":{"gradecard":[]}}
        """.trimIndent()
        assertTrue(portal.gradeCard(semester, program).entries.isEmpty())
        assertEquals(false, semester.isGradeCardComplete)
    }

    @Test
    fun `partial grade discovery does not hide expired sessions`() = runBlocking {
        replies["/studentgradecard/getregistrationList"] = 401 to ""
        assertThrows<PortalException.SessionExpired> { portal.gradeCardSemesters(includePartial = true) }
        assertFalse(seen.containsKey("/studentchoiceprint/getsemestercodelist"))
        replies.remove("/studentgradecard/getregistrationList")
        replies["/studentchoiceprint/getsemestercodelist"] = 401 to ""
        assertThrows<PortalException.SessionExpired> { portal.gradeCardSemesters(includePartial = true) }
        Unit
    }

    @Test
    fun `grade card fetching does not hide failures other than no data`() = runBlocking {
        replies["/studentgradecard/showstudentgradecard"] = 417 to """
            {"status":{"responseStatus":"Failure","errors":["GRADE CARD UNAVAILABLE"]}}
        """.trimIndent()
        assertThrows<PortalException.PortalError> { portal.gradeCard(Semester("REG", "2026ODDSEM")) }
        Unit
    }

    @Test
    fun `ordinary semesters have unknown grade card completeness`() = runBlocking {
        assertNull(Semester("REG", "2026ODDSEM").isGradeCardComplete)
        val semester = portal.choiceSemesters().first()
        assertNull(semester.isGradeCardComplete)
        assertNull(semester.gradeCardSource)
    }

    @Test
    fun me() = runBlocking {
        val p = portal.personalInfo()
        assertEquals(2, p.qualifications.size)
        assertNotNull(p.photo.photo)
        assertTrue(portal.bankInfo().bank.isNotEmpty())
        assertNotNull(portal.hostel())
        assertEquals(5, portal.fees().heads.size)
        assertTrue(portal.feedbackEvents().isEmpty())
        assertNull(seen["/studentpersinfo/getstudent-personalinformation"]!!["stynumber"])
    }

    @Test
    fun feedback() = runBlocking {
        val ev = FeedbackEvent("EV1", "ODD 2026 FEEDBACK", "FB1")
        val rows = portal.feedbackGrid(ev)
        assertEquals(2, rows.size)
        assertEquals(listOf("TEST TEACHER", "OTHER TEACHER"), rows.map { it.facultyName })
        val row = rows.first()
        assertEquals("TEST TEACHER", row.facultyName)
        assertEquals("TEST SUBJECT", row.subjectName)
        assertEquals("L", row.component)
        assertEquals(setOf("instituteid", "studentid", "eventid"), seen["/feedbackformcontroller/getGriddataForFeedback"]!!.keys)

        portal.submitFeedback(ev, row, Rating.VERY_GOOD)
        val q = seen["/feedbackformcontroller/getIemQuestion"]!!
        assertEquals(
            setOf("instituteid", "studentid", "eventid", "eventdescription", "feedbackcode", "gridDataAcademicYearAndProgramWise",
                "facultyid", "facultyname", "registrationid", "subjectcode", "subjectcomponentcode", "subjectcomponentid", "subjectdesc", "subjectid"),
            q.keys,
        )
        assertEquals("EMP0001", q["facultyid"]!!.jsonPrimitive.content)
        assertEquals("TEST SUBJECT", q["subjectdesc"]!!.jsonPrimitive.content)

        val save = seen["/feedbackformcontroller/savedatalist"]!!
        assertEquals(
            setOf("instituteid", "studentid", "eventid", "subjectid", "facultyid", "registrationid", "questionid", "facultycomments",
                "coursecomments", "qualifyingExamList", "appearedForExam", "additionalSuggestions"),
            save.keys,
        )
        // ids go back with the type they came in
        assertEquals(JsonPrimitive(1001), save["registrationid"])
        assertEquals("M1", save["studentid"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, save["facultycomments"])
        assertEquals("N", save["appearedForExam"]!!.jsonPrimitive.content)
        assertEquals(1, save["qualifyingExamList"]!!.jsonArray.size)
        val qs = save["questionid"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Q1", "Q2"), qs.map { it["questionid"]!!.jsonPrimitive.content })
        assertTrue(qs.all { it["rating"]!!.jsonPrimitive.content == "VERY GOOD" })
        assertTrue(qs.all { it["ratingid"]!!.jsonPrimitive.content == "RATING1" })
        assertTrue(qs.all { it["applicablefor"]!!.jsonPrimitive.content == "L,P" })
        assertEquals(JsonPrimitive(2), qs[1]["sequence"])
    }

    @Test
    fun registration() = runBlocking {
        val sems = portal.choiceSemesters()
        assertEquals(listOf("2026ODDSEM", "2026EVESEM"), sems.map { it.code })
        assertTrue(seen["/studentchoiceprint/getsemestercodelist"]!!.isEmpty())
        val choices = portal.subjectChoices(sems.first())
        assertEquals(setOf("instituteid", "clientid", "registrationid"), seen["/studentchoiceprint/getsubjectpreference"]!!.keys)
        val de = choices.filter { it.basket == "DE-2" }.sortedBy { it.preference }
        assertEquals("FIRST PICK", de.first().name)
        assertTrue(de.first().isAllotted && de.first().isElective)
        assertTrue(!de.last().isAllotted)

        val mooc = portal.moocStatus(portal.moocSemesters().single())
        assertEquals(setOf("instituteid", "registrationid"), seen["/moocsubjectstatus/getsubjectstatus"]!!.keys)
        val done = mooc.requests.first()
        assertEquals("26B12CS318" to "FUNDAMENTALS OF TEST-DRIVEN THINGS", done.replaces)
        assertEquals(listOf("Submitted", "Review", "Approved"), done.stages.map { it.title })
        assertEquals(LocalDate.of(2026, 7, 30), done.stages[1].at!!.toLocalDate())
        assertEquals("ALPHA REVIEWER", done.stages[1].by)
        assertNull(done.stages[0].by)
        assertTrue(done.isApproved)
        val waiting = mooc.requests.last()
        assertEquals(listOf(true, false), waiting.stages.map { it.done })
        assertEquals("Review", waiting.stages[1].title)
        assertTrue(!waiting.isApproved)
    }
}
