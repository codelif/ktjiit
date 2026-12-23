package `in`.codelif.ktjiit.api

import `in`.codelif.ktjiit.auth.Session
import `in`.codelif.ktjiit.http.PortalException
import `in`.codelif.ktjiit.http.Transport
import `in`.codelif.ktjiit.marks.MarksParser
import `in`.codelif.ktjiit.marks.MarksReport
import `in`.codelif.ktjiit.model.*
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * typed calls for one signed in student. payload keys (typos included) and the
 * plain vs encrypted choice come straight from the portal bundle, don't "fix" them.
 */
public class Portal(public val session: Session, private val transport: Transport) {

    private val iid get() = session.instituteId

    private suspend inline fun <reified T> call(path: String, encrypt: Boolean, noinline body: JsonObjectBuilder.() -> Unit): T =
        Transport.json.decodeFromJsonElement(transport.post(path, session.token, buildJsonObject(body), encrypt))

    private suspend inline fun <reified T> listOrEmpty(empty: T, block: () -> T): T = try {
        block()
    } catch (e: PortalException.PortalError) {
        if (e.isNoData) empty else throw e
    }

    // attendance

    public suspend fun attendanceMeta(): AttendanceMeta =
        call("/StudentClassAttendance/getstudentInforegistrationforattendence", encrypt = false) { put("instituteid", iid) }

    public suspend fun attendance(semester: Semester, semesterNumber: String): AttendanceDetail =
        listOrEmpty(AttendanceDetail()) {
            call("/StudentClassAttendance/getstudentattendancedetail", encrypt = false) {
                put("instituteid", iid)
                put("registrationcode", semester.code)
                put("registrationid", semester.id)
                put("stynumber", semesterNumber)
            }
        }

    /** class by class list, pass a subset of components to split L/T/P */
    public suspend fun dailyAttendance(
        semester: Semester,
        subject: SubjectAttendance,
        components: List<String> = subject.components,
    ): DailyAttendance = listOrEmpty(DailyAttendance()) {
        call("/StudentClassAttendance/getstudentsubjectpersentage", encrypt = false) {
            put("instituteid", iid)
            put("subjectid", subject.subjectId)
            put("registrationid", semester.id)
            putJsonArray("cmpidkey") { components.forEach { c -> addJsonObject { put("subjectcomponentid", c) } } }
            put("subjectcode", subject.code)
            put("registrationcode", semester.code)
        }
    }

    // subjects

    public suspend fun subjectSemesters(): List<Semester> =
        call<RegistrationsResponse>("/reqsubfaculty/getregistrationList", encrypt = false) { put("instituteid", iid) }.registrations

    public suspend fun registeredSubjects(semester: Semester): RegisteredSubjects = listOrEmpty(RegisteredSubjects()) {
        call("/reqsubfaculty/getfaculties", encrypt = false) {
            put("studentid", session.memberId)
            put("instituteid", iid)
            put("registrationid", semester.id)
        }
    }

    public suspend fun credits(): Credits =
        call("/feedbackformcontroller/getCreadits", encrypt = false) { put("enrollmentNo", session.enrollmentNo) }

    // exams

    public suspend fun examSemesters(): List<Semester> = listOrEmpty(emptyList()) {
        call<ExamSemestersResponse>("/studentcommonsontroller/getsemestercode-withstudentexamevents", encrypt = false) {
            put("clientid", session.clientId)
            put("instituteid", iid)
        }.semesterCodeinfo.semestercode
    }

    public suspend fun examEvents(semester: Semester): List<ExamEvent> = listOrEmpty(emptyList()) {
        call<ExamEventsResponse>("/studentcommonsontroller/getstudentexamevents", encrypt = false) {
            put("instituteid", iid)
            put("registationid", semester.id)
        }.eventcode.examevent
    }

    public suspend fun examSchedule(event: ExamEvent): List<ExamSlot> = listOrEmpty(emptyList()) {
        call<ExamScheduleResponse>("/studentsttattview/getstudent-examschedule", encrypt = false) {
            put("instituteid", iid)
            put("exameventid", event.id)
            put("registrationid", event.semesterId)
        }.subjectinfo
    }

    // marks

    public suspend fun marksSemesters(): List<Semester> = listOrEmpty(emptyList()) {
        call<MarksSemestersResponse>("/studentcommonsontroller/getsemestercode-exammarks", encrypt = false) {
            put("instituteid", iid)
        }.semestercode
    }

    public suspend fun marksPdf(semester: Semester): ByteArray =
        transport.bytes("/studentsexamview/printstudent-exammarks/$iid/${semester.id}/${semester.code}", session.token)

    public suspend fun marks(semester: Semester): MarksReport = MarksParser.parse(marksPdf(semester))

    /** json flavour of marks, only one record per subject so the app uses the pdf */
    public suspend fun marksJson(semester: Semester): JsonElement =
        transport.post("/studentsexamview/getstudent-exammarks", session.token, buildJsonObject {
            put("instituteid", iid)
            put("registrationid", semester.id)
        }, encrypt = false)

    // grades

    /** officially released grade cards only; use the overload to include partial candidates */
    public suspend fun gradeCardSemesters(): List<Semester> = gradeCardSemesters(includePartial = false)

    /**
     * With [includePartial], also includes semesters from choice print that may have unpublished or partial grades.
     * Matches official semesters by id or code and keeps their ids authoritative, without duplicate semesters.
     * Choice-print order is preserved, followed by any remaining official semesters.
     */
    public suspend fun gradeCardSemesters(includePartial: Boolean): List<Semester> {
        val complete = listOrEmpty(emptyList()) {
            call<RegistrationsResponse>("/studentgradecard/getregistrationList", encrypt = false) {
                put("instituteid", iid)
            }.registrations
        }.map { it.copy(isGradeCardComplete = true, gradeCardSource = "studentgradecard") }
        if (!includePartial) return complete

        val completeById = complete.associateBy { it.id }
        val completeByCode = complete.filter { it.code.isNotBlank() }.associateBy { it.code }
        val semesters = linkedMapOf<String, Semester>()
        for (semester in choiceSemesters()) {
            val candidate = completeById[semester.id] ?: completeByCode[semester.code]
                ?: semester.copy(isGradeCardComplete = false, gradeCardSource = "studentchoiceprint")
            semesters.putIfAbsent(candidate.id, candidate)
        }
        for (semester in complete) {
            semesters.putIfAbsent(semester.id, semester)
        }
        return semesters.values.toList()
    }

    public suspend fun program(): StudentProgram =
        call<StudentProgramResponse>("/studentgradecard/getstudentinfo", encrypt = false) { put("instituteid", iid) }.studentinfo

    /** fetch available subject grades, including partial cards, resolving program metadata automatically */
    public suspend fun gradeCard(semester: Semester): GradeCard = gradeCard(semester, program())

    /** no grades published yet is an empty card, not evidence of an officially complete result */
    public suspend fun gradeCard(semester: Semester, program: StudentProgram): GradeCard = listOrEmpty(GradeCard()) {
        call("/studentgradecard/showstudentgradecard", encrypt = false) {
            put("instituteid", iid)
            put("registrationid", semester.id)
            put("branchid", program.branchId)
            put("programid", program.programId)
        }
    }

    /** sgpa/cgpa for every finished semester */
    public suspend fun semesterResults(currentSemester: String): List<SemesterResult> = listOrEmpty(emptyList()) {
        call<SemesterResultsResponse>("/studentsgpacgpa/getallsemesterdata", encrypt = false) {
            put("instituteid", iid)
            put("studentid", session.memberId)
            put("stynumber", currentSemester)
        }.semesterList
    }

    // me

    public suspend fun personalInfo(): PersonalInfo =
        call("/studentpersinfo/getstudent-personalinformation", encrypt = false) { put("instituteid", iid) }

    public suspend fun bankInfo(): BankInfo =
        call<BankResponse>("/studentbankdetails/getstudentbankinfo", encrypt = false) { put("instituteid", iid) }.bankinfo

    public suspend fun hostel(): HostelInfo? = listOrEmpty(null) {
        call<HostelResponse>("/myhostelallocationdetail/gethostelallocationdetail", encrypt = false) { put("instituteid", iid) }
            .presenthosteldetail
    }

    public suspend fun fees(): FeeSummary = listOrEmpty(FeeSummary()) {
        call("/studentfeeledger/loadfeesummary", encrypt = false) { put("instituteid", iid) }
    }

    // registration, read only

    public suspend fun choiceSemesters(): List<Semester> = listOrEmpty(emptyList()) {
        call<ChoiceSemestersResponse>("/studentchoiceprint/getsemestercodelist", encrypt = false) {}.registrationcodelist
    }

    public suspend fun subjectChoices(semester: Semester): List<SubjectChoice> = listOrEmpty(emptyList()) {
        call<SubjectChoicesResponse>("/studentchoiceprint/getsubjectpreference", encrypt = false) {
            put("instituteid", iid)
            put("clientid", session.clientId)
            put("registrationid", semester.id)
        }.subjectpreferencegrid
    }

    public suspend fun moocSemesters(): List<Semester> = listOrEmpty(emptyList()) {
        call("/moocsubjectstatus/getsemestercodelist", encrypt = false) { put("instituteid", iid) }
    }

    public suspend fun moocStatus(semester: Semester): MoocStatus = listOrEmpty(MoocStatus()) {
        call("/moocsubjectstatus/getsubjectstatus", encrypt = false) {
            put("instituteid", iid)
            put("registrationid", semester.id)
        }
    }

    public suspend fun feedbackEvents(): List<FeedbackEvent> = listOrEmpty(emptyList()) {
        call<FeedbackEventsResponse>("/feedbackformcontroller/getFeedbackEvent", encrypt = false) {
            put("instituteid", iid)
            put("studentid", session.memberId)
        }.eventList
    }

    /** every teacher and component still to be rated in an open feedback event */
    public suspend fun feedbackGrid(event: FeedbackEvent): List<FeedbackRow> = listOrEmpty(emptyList()) {
        call<FeedbackGridResponse>("/feedbackformcontroller/getGriddataForFeedback", encrypt = false) {
            put("instituteid", iid)
            put("studentid", session.memberId)
            put("eventid", event.id)
        }.gridData.filter { it["feedbackdate"] == JsonNull }.map(::FeedbackRow)
    }

    /** fetches the form using the same row projection as the portal's feedback dialog */
    public suspend fun feedbackQuestions(event: FeedbackEvent, row: FeedbackRow): List<JsonObject> =
        call<FeedbackQuestionsResponse>("/feedbackformcontroller/getIemQuestion", encrypt = false) {
            put("instituteid", iid)
            put("studentid", session.memberId)
            put("eventid", event.id)
            put("eventdescription", event.description)
            put("feedbackcode", event.code)
            put("gridDataAcademicYearAndProgramWise", 0)
            for ((to, from) in QUESTION_KEYS) row.raw[from]?.let { put(to, it) }
        }.questionList

    /**
     * rates one row, every question the same. the only call in here that writes:
     * no retries, and the app shows what's about to go before it calls this.
     */
    public suspend fun submitFeedback(event: FeedbackEvent, row: FeedbackRow, rating: Rating): JsonElement {
        val questions = feedbackQuestions(event, row)
        if (questions.isEmpty()) throw PortalException.PortalError(listOf("no questions for ${row.subjectCode}"), 0)
        return try {
            transport.post(
                "/feedbackformcontroller/savedatalist", session.token,
                feedbackPayload(iid, session.memberId, event, row, questions, rating), encrypt = false, retry = false,
            )
        } catch (e: PortalException) {
            if (e !is PortalException.Network && e !is PortalException.EmptyResponse) throw e
            // A write response can be lost after the server commits it. Reconcile before exposing a retry.
            val stillPending = try {
                feedbackGrid(event).any { it.key == row.key }
            } catch (_: PortalException) {
                throw e
            }
            if (stillPending) throw e
            JsonPrimitive("Success")
        }
    }

    private companion object {
        // question payload key to grid key, as the current portal dialog maps them
        val QUESTION_KEYS = listOf(
            "facultyid" to "employeeid", "facultyname" to "employeename", "registrationid" to "registrationid",
            "subjectcode" to "subjectcode", "subjectcomponentcode" to "subjectcomponentcode",
            "subjectcomponentid" to "subjectcomponentid", "subjectdesc" to "subjectdesc", "subjectid" to "subjectid",
            "ratingid" to "ratingid", "programid" to "programid", "academicyear" to "academicyear",
        )
    }
}

/** savedatalist's body: each question as the portal sent it plus its rating, comments left empty */
internal fun feedbackPayload(
    instituteId: String,
    studentId: String,
    event: FeedbackEvent,
    row: FeedbackRow,
    questions: List<JsonObject>,
    rating: Rating,
): JsonObject = buildJsonObject {
    put("instituteid", instituteId)
    put("studentid", studentId)
    put("eventid", event.id)
    put("subjectid", row.raw["subjectid"] ?: JsonNull)
    put("facultyid", row.raw["employeeid"] ?: JsonNull)
    put("registrationid", row.raw["registrationid"] ?: JsonNull)
    row.raw["programid"]?.let { put("programid", it) }
    row.raw["academicyear"]?.let { put("academicyear", it) }
    putJsonArray("questionid") {
        questions.forEach { q ->
            if ((q["subjective"] as? JsonPrimitive)?.contentOrNull == "Y") {
                throw PortalException.PortalError(listOf("subjective feedback question is not supported"), 0)
            }
            val answer = ((q["ratingmap"] as? JsonObject)?.get(rating.value) as? JsonPrimitive)?.contentOrNull
                ?: throw PortalException.PortalError(listOf("${rating.value} is not accepted for this feedback question"), 0)
            add(JsonObject(q + ("rating" to JsonPrimitive(answer))))
        }
    }
    put("facultycomments", JsonNull)
    put("coursecomments", JsonNull)
    putJsonArray("qualifyingExamList") {
        addJsonObject {
            put("file", JsonNull)
            put("fileName", "")
            put("nameOfExamination", "")
            put("organizingBody", "")
            put("yearMonthAppeared", "")
            put("qualified", "R")
            put("rank", "")
            put("base64FileContent", "")
        }
    }
    put("appearedForExam", "N")
    put("additionalSuggestions", JsonNull)
}
