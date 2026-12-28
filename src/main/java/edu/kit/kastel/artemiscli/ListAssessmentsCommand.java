package edu.kit.kastel.artemiscli;

import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import edu.kit.kastel.sdq.artemis4j.client.AssessmentType;
import edu.kit.kastel.sdq.artemis4j.client.ResultDTO;
import edu.kit.kastel.sdq.artemis4j.grading.CorrectionRound;
import edu.kit.kastel.sdq.artemis4j.grading.Exercise;
import edu.kit.kastel.sdq.artemis4j.grading.Participation;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingSubmission;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingSubmissionWithResults;
import edu.kit.kastel.sdq.artemis4j.grading.TextExercise;
import edu.kit.kastel.sdq.artemis4j.grading.TextSubmission;
import edu.kit.kastel.sdq.artemis4j.grading.User;
import picocli.CommandLine;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.csv.CsvMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@CommandLine.Command(name = "list-assessments", mixinStandardHelpOptions = true,
    description = "Lists the manual assessments of a programming or text exercise. Requires instructor permissions.")
public class ListAssessmentsCommand implements Command {
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final String ROW_FORMAT = "%-10s  %-10s  %-35s  %-35s  %-6s  %-13s  %s%n";

    @CommandLine.ParentCommand
    private Main parent;

    @CommandLine.Option(names = {"--exercise"}, description = "The id, name or short name of the exercise.", required = true)
    private String exerciseName;

    @CommandLine.Option(names = {"--student"}, description = "Only show assessments of this student. Either the username, the artemis id or a part of the name.")
    private String student;

    @CommandLine.Option(names = {"--review"}, description = "Only show assessments that have a review round, these are the ones of the second correction round.")
    private boolean onlyReview;

    @CommandLine.Option(names = {"--format"}, description = "The output format: ${COMPLETION-CANDIDATES}. Default: ${DEFAULT-VALUE}.")
    private Format format = Format.TABLE;

    @CommandLine.Option(names = {"--output"}, description = "Writes the output to this file instead of stdout.")
    private Path outputFile;

    private enum Format {
        TABLE, JSON, CSV
    }

    private record AssessmentRow(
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

    private record Submission(long id, ZonedDateTime submissionDate, Participation participation, List<ResultDTO> results) {
        private Submission {
            // only manual results have an assessor
            results = results.stream().filter(result -> result != null && result.assessor() != null).toList();
        }

        private static Submission of(TextSubmission submission) {
            // text exercises of a course only have one correction round, so the latest result is sufficient
            return new Submission(submission.getId(), submission.getSubmissionDate(), submission.getParticipation(), submission.getLatestResult().stream().toList());
        }

        private static Submission of(ProgrammingSubmission submission) {
            return new Submission(submission.getId(), submission.getSubmissionDate(), submission.getParticipation(), submission.getDTO().nonAutomaticResults());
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

        ExerciseData data = fetchData(exercise);
        List<AssessmentRow> rows = data.submissions().stream()
            .filter(submission -> this.student == null || matchesStudent(submission.participation(), this.student))
            .flatMap(submission -> toRows(submission, data.maxPoints()))
            // the review round works on the result of the second round
            .filter(row -> !this.onlyReview || row.round() == CorrectionRound.SECOND)
            .sorted(Comparator.comparing(AssessmentRow::studentLogin))
            .toList();

        this.write(this.serialize(rows));
    }

    private String serialize(List<AssessmentRow> rows) {
        return switch (this.format) {
            case TABLE -> toTable(rows);
            case JSON -> JsonMapper.builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build()
                .writeValueAsString(rows) + System.lineSeparator();
            case CSV -> {
                var mapper = new CsvMapper();
                yield mapper.writer(mapper.schemaFor(AssessmentRow.class).withHeader()).writeValueAsString(rows);
            }
        };
    }

    private void write(String output) throws IOException {
        if (this.outputFile != null) {
            Files.writeString(this.outputFile, output);
        } else if (this.format == Format.TABLE) {
            System.out.print(output);
        } else {
            // JSON and CSV have to be UTF-8, independent of the console encoding
            System.out.writeBytes(output.getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }
    }

    private static Stream<AssessmentRow> toRows(Submission submission, double maxPoints) {
        Participation participation = submission.participation();
        User student = participation.getStudent().orElse(null);

        // the n-th result belongs to the n-th correction round
        return IntStream.range(0, submission.results().size()).mapToObj(index -> {
            ResultDTO result = submission.results().get(index);
            User assessor = new User(result.assessor());

            return new AssessmentRow(
                result.id(),
                submission.id(),
                participation.getId(),
                submission.submissionDate(),
                student == null ? null : student.getId(),
                participation.toString(),
                student == null ? null : fullName(student),
                assessor.getId(),
                assessor.getLogin(),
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
                text.fetchSubmissions(0, false).stream().map(Submission::of).toList()
            );
            case ProgrammingExercise programming -> new ExerciseData(
                programming.getMaxPoints(),
                programming.fetchAllSubmissions().stream()
                    .map(ProgrammingSubmissionWithResults::getSubmission)
                    .map(Submission::of)
                    .toList()
            );
            default -> throw new IllegalStateException("Unsupported exercise type: " + exercise.getClass());
        };
    }

    private static boolean matchesStudent(Participation participation, String searchTerm) {
        // the participant identifier is the username for individual participations
        return searchTerm.equalsIgnoreCase(participation.getParticipantIdentifier())
            || participation.getStudent()
                .map(user -> searchTerm.equals("" + user.getId()) || fullName(user).toLowerCase().contains(searchTerm.toLowerCase()))
                .orElse(false);
    }

    private static String fullName(User user) {
        return Stream.of(user.getFirstName(), user.getLastName()).filter(Objects::nonNull).collect(Collectors.joining(" "));
    }

    private static String describe(String login, String name) {
        return name == null ? login : "%s (%s)".formatted(login, name);
    }
}
