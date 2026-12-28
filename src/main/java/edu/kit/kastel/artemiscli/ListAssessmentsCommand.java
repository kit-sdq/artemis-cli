package edu.kit.kastel.artemiscli;

import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import edu.kit.kastel.sdq.artemis4j.client.ArtemisClient;
import edu.kit.kastel.sdq.artemis4j.client.ArtemisRequest;
import edu.kit.kastel.sdq.artemis4j.client.AssessmentType;
import edu.kit.kastel.sdq.artemis4j.client.FeedbackDTO;
import edu.kit.kastel.sdq.artemis4j.client.FeedbackType;
import edu.kit.kastel.sdq.artemis4j.client.ParticipationDTO;
import edu.kit.kastel.sdq.artemis4j.client.ProgrammingSubmissionDTO;
import edu.kit.kastel.sdq.artemis4j.client.ResultDTO;
import edu.kit.kastel.sdq.artemis4j.client.TextSubmissionDTO;
import edu.kit.kastel.sdq.artemis4j.client.UserDTO;
import edu.kit.kastel.sdq.artemis4j.grading.CorrectionRound;
import edu.kit.kastel.sdq.artemis4j.grading.Course;
import edu.kit.kastel.sdq.artemis4j.grading.Exercise;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingSubmission;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingSubmissionWithResults;
import edu.kit.kastel.sdq.artemis4j.grading.TextExercise;
import picocli.CommandLine;
import tools.jackson.databind.json.JsonMapper;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@CommandLine.Command(name = "list-assessments", mixinStandardHelpOptions = true,
    description = "Lists the manual assessments of a programming or text exercise. Requires instructor permissions.")
public class ListAssessmentsCommand implements Command {
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final String ROW_FORMAT = "%-10s  %-10s  %-35s  %-35s  %-6s  %-13s  %s%n";

    private static final int PARALLEL_REQUESTS = 8;

    @CommandLine.ParentCommand
    private Main parent;

    @CommandLine.Option(names = {"--exercise"}, description = "The id, name or short name of the exercise.", required = true)
    private String exerciseName;

    @CommandLine.Option(names = {"--student"}, description = "Only show assessments of this student. Either the username, the artemis id or a part of the name.")
    private String student;

    @CommandLine.Option(names = {"--review"}, description = "Only show assessments that have been changed in a review, i.e. that have suppressed annotations.")
    private boolean onlyReview;

    @CommandLine.Mixin
    private OutputOptions output;

    record AssessmentRow(
        long assessmentId,
        long submissionId,
        long participationId,
        ZonedDateTime submissionDate,
        // will be null for team submissions
        Long studentId,
        // username of student or name of the team
        String studentLogin,
        String studentName,
        long assessorId,
        String assessorLogin,
        String assessorName,
        CorrectionRound round,
        AssessmentType assessmentType,
        double points,
        double maxPoints,
        // will be null if the assessment has not been submitted yet
        ZonedDateTime assessmentDate
    ) {
    }

    // This uses the DTOs, because artemis4j's User does not expose the full name of a user
    private record Submission(long id, ZonedDateTime submissionDate, ParticipationDTO participation, List<ResultDTO> results) {
        private Submission {
            // only manual results have an assessor
            results = results.stream().filter(result -> result != null && result.assessor() != null).toList();
        }

        private static Submission of(TextSubmissionDTO submission) {
            // text exercises of a course only have one correction round, so the latest result is sufficient
            var results = Objects.requireNonNullElse(submission.results(), List.<ResultDTO>of());
            var latestResult = results.subList(Math.max(0, results.size() - 1), results.size());

            return new Submission(submission.id(), submission.submissionDate(), submission.participation(), latestResult);
        }

        private static Submission of(ProgrammingSubmissionDTO submission) {
            return new Submission(submission.id(), submission.submissionDate(), submission.participation(), submission.nonAutomaticResults());
        }
    }

    private record ExerciseData(double maxPoints, List<Submission> submissions) {
    }

    @Override
    public void execute() throws Exception {
        var course = this.parent.course();
        Exercise exercise = ArtemisUtil.findExercise(
            Stream.concat(ArtemisUtil.allProgrammingExercises(course), course.getTextExercises().stream()),
            this.exerciseName
        );

        List<AssessmentRow> rows = findRows(course, exercise, this.student, this.onlyReview);
        this.output.write(rows, AssessmentRow.class, ListAssessmentsCommand::toTable);
    }

    static List<AssessmentRow> findRows(Course course, Exercise exercise, String student, boolean onlyReview)
        throws ArtemisNetworkException, InterruptedException, ExecutionException {
        ExerciseData data = fetchData(exercise);
        List<AssessmentRow> rows = data.submissions().stream()
            .filter(submission -> student == null || matchesStudent(submission.participation(), student))
            .flatMap(submission -> toRows(submission, data.maxPoints()))
            .sorted(Comparator.comparing(AssessmentRow::studentLogin))
            .toList();

        if (onlyReview) {
            rows = reviewedRows(course.getConnection().getClient(), rows);
        }

        return rows;
    }

    private static List<AssessmentRow> reviewedRows(ArtemisClient client, List<AssessmentRow> rows) throws InterruptedException, ExecutionException {
        // the review round works on the result of the second round
        List<AssessmentRow> secondRound = rows.stream().filter(row -> row.round() == CorrectionRound.SECOND).toList();
        System.err.printf("Checking %d assessment(s) of the second round for changes...%n", secondRound.size());

        // every assessment needs at least one request, so they are checked in parallel
        try (var executor = Executors.newFixedThreadPool(PARALLEL_REQUESTS)) {
            var checks = executor.invokeAll(secondRound.stream()
                .<Callable<Boolean>>map(row -> () -> hasSuppressedAnnotation(client, row))
                .toList());

            List<AssessmentRow> reviewed = new ArrayList<>();
            for (int i = 0; i < secondRound.size(); i++) {
                if (checks.get(i).get()) {
                    reviewed.add(secondRound.get(i));
                }
            }

            return reviewed;
        }
    }

    private static boolean hasSuppressedAnnotation(ArtemisClient client, AssessmentRow row) throws ArtemisNetworkException {
        // The annotations are stored as JSON in special feedbacks. artemis4j would also load all other long feedbacks,
        // and needs a grading config to parse the annotations, so they are read directly.
        FeedbackDTO[] feedbacks = ArtemisRequest.get()
            .path(List.of("assessment", "participations", row.participationId(), "results", row.assessmentId(), "details"))
            .executeAndDecode(client, FeedbackDTO[].class);

        for (FeedbackDTO feedback : feedbacks) {
            if (feedback.type() != FeedbackType.MANUAL_UNREFERENCED || !"CLIENT_DATA".equals(feedback.text())) {
                continue;
            }

            String json = Boolean.TRUE.equals(feedback.hasLongFeedbackText())
                ? FeedbackDTO.fetchLongFeedback(client, feedback.id())
                : feedback.detailText();
            if (JsonMapper.shared().readTree(json).findValues("suppressedByUserLogin").stream().anyMatch(login -> !login.isNull())) {
                return true;
            }
        }

        return false;
    }

    private static Stream<AssessmentRow> toRows(Submission submission, double maxPoints) {
        ParticipationDTO participation = submission.participation();
        UserDTO student = participation.student();

        // the n-th result belongs to the n-th correction round
        return IntStream.range(0, submission.results().size()).mapToObj(index -> {
            ResultDTO result = submission.results().get(index);
            UserDTO assessor = result.assessor();

            return new AssessmentRow(
                result.id(),
                submission.id(),
                participation.id(),
                submission.submissionDate(),
                student == null ? null : student.id(),
                login(participation),
                student == null ? null : fullName(student),
                assessor.id(),
                assessor.login(),
                fullName(assessor),
                index == 0 ? CorrectionRound.FIRST : CorrectionRound.SECOND,
                result.assessmentType(),
                // the score is in percent of the maximum points
                Math.round(result.score() * maxPoints) / 100.0,
                maxPoints,
                result.completionDate()
            );
        });
    }

    private static String toTable(List<AssessmentRow> rows) {
        String header = ROW_FORMAT.formatted("ASSESSMENT", "SUBMISSION", "STUDENT", "ASSESSOR", "ROUND", "POINTS", "SUBMITTED");

        return header + rows.stream()
            .map(row -> ROW_FORMAT.formatted(
                row.assessmentId(),
                row.submissionId(),
                describe(row.studentLogin(), row.studentName()),
                describe(row.assessorLogin(), row.assessorName()),
                row.round(),
                String.format(Locale.ROOT, "%.2f/%.2f", row.points(), row.maxPoints()),
                row.assessmentDate() == null ? "no (locked)" : DATE_FORMAT.format(row.assessmentDate())
            ))
            .collect(Collectors.joining());
    }

    private static ExerciseData fetchData(Exercise exercise) throws ArtemisNetworkException {
        return switch (exercise) {
            case TextExercise text -> new ExerciseData(
                text.getMaxPoints(),
                TextSubmissionDTO.fetchAll(text.getCourse().getConnection().getClient(), text.getId(), 0, false).stream()
                    .map(Submission::of)
                    .toList()
            );
            case ProgrammingExercise programming -> new ExerciseData(
                programming.getMaxPoints(),
                programming.fetchAllSubmissions().stream()
                    .map(ProgrammingSubmissionWithResults::getSubmission)
                    .map(ProgrammingSubmission::getDTO)
                    .map(Submission::of)
                    .toList()
            );
            default -> throw new IllegalStateException("Unsupported exercise type: " + exercise.getClass());
        };
    }

    private static boolean matchesStudent(ParticipationDTO participation, String searchTerm) {
        UserDTO student = participation.student();

        return searchTerm.equalsIgnoreCase(login(participation))
            || student != null && (searchTerm.equals("" + student.id()) || fullName(student).toLowerCase().contains(searchTerm.toLowerCase()));
    }

    // the participant identifier is the username for individual participations and the team name for teams
    private static String login(ParticipationDTO participation) {
        if (participation.participantIdentifier() != null) {
            return participation.participantIdentifier();
        }

        return participation.student() == null ? "Participation " + participation.id() : participation.student().login();
    }

    private static String fullName(UserDTO user) {
        // newer artemis versions only send the full name, older ones the first and last name
        if (user.name() != null) {
            return user.name();
        }

        return Stream.of(user.firstName(), user.lastName()).filter(Objects::nonNull).collect(Collectors.joining(" "));
    }

    private static String describe(String login, String name) {
        return name == null || name.isBlank() ? login : "%s (%s)".formatted(login, name);
    }
}
