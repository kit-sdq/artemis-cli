package edu.kit.kastel.artemiscli;

import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import edu.kit.kastel.sdq.artemis4j.client.AnnotationSource;
import edu.kit.kastel.sdq.artemis4j.grading.Annotation;
import edu.kit.kastel.sdq.artemis4j.grading.Assessment;
import edu.kit.kastel.sdq.artemis4j.grading.CorrectionRound;
import edu.kit.kastel.sdq.artemis4j.grading.PackedAssessment;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingSubmissionWithResults;
import edu.kit.kastel.sdq.artemis4j.grading.UserIdentifier;
import edu.kit.kastel.sdq.artemis4j.grading.location.LineColumn;
import edu.kit.kastel.sdq.artemis4j.grading.metajson.AnnotationMappingException;
import edu.kit.kastel.sdq.artemis4j.grading.penalty.GradingConfig;
import edu.kit.kastel.sdq.artemis4j.grading.penalty.RatingGroup;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@CommandLine.Command(name = "show-assessment", mixinStandardHelpOptions = true,
    description = "Shows the annotations of an assessment of a programming exercise. Requires instructor permissions.")
public class ShowAssessmentCommand implements Command {
    private static final String ROW_FORMAT = "%-25s  %-50s  %-9s  %-19s  %-12s  %-13s  %-40s  %s%n";

    @CommandLine.ParentCommand
    private Main parent;

    @CommandLine.Option(names = {"--exercise"}, description = "The id, name or short name of the exercise.", required = true)
    private String exerciseName;

    @CommandLine.Option(names = {"--config"}, description = "The grading config of the exercise.", required = true)
    private Path configFile;

    @CommandLine.Parameters(index = "0", description = "The id of the assessment, as shown by list-assessments.")
    private long assessmentId;

    @CommandLine.Option(names = {"--diff"}, description = "Only show annotations that differ from the previous round: the second round is compared with the first, with --review the review is compared with the second round.")
    private boolean diff;

    @CommandLine.Option(names = {"--review"}, description = "With --diff, shows what has been changed in the review round.")
    private boolean review;

    @CommandLine.Mixin
    private OutputOptions output;

    enum Change {
        ADDED, REMOVED, EDITED, SUPPRESSED
    }

    record AnnotationRow(
        String uuid,
        String mistakeType,
        String filePath,
        // lines and columns start at 1, the columns are null if the whole line is annotated
        int startLine,
        Integer startColumn,
        int endLine,
        Integer endColumn,
        AnnotationSource source,
        String createdBy,
        // will be null if the annotation is not suppressed
        String suppressedBy,
        String customMessage,
        Double customScore,
        List<String> classifiers,
        Integer annotationLimit,
        // will be null without --diff, like the points
        Change change,
        String ratingGroup,
        // the points of the whole rating group, because penalties can not be attributed to single annotations
        Double groupPointsBefore,
        Double groupPointsChange
    ) {
        String lines() {
            return this.startLine == this.endLine ? "" + this.startLine : this.startLine + "-" + this.endLine;
        }

        private static AnnotationRow of(Annotation annotation, Change change, Assessment before, Assessment after) {
            LineColumn start = annotation.getLocation().start();
            LineColumn end = annotation.getLocation().end();
            // the limits of the outermost rating group apply to all of its subgroups
            RatingGroup group = annotation.getMistakeType().getRatingGroup();
            while (group.getParent() != null) {
                group = group.getParent();
            }

            return new AnnotationRow(
                annotation.getUUID(),
                annotation.getMistakeType().getId(),
                annotation.getFilePath(),
                annotation.getDisplayLine(),
                start.column().map(column -> column + 1).orElse(null),
                end.line() + 1,
                end.column().map(column -> column + 1).orElse(null),
                annotation.getSource(),
                annotation.getCreator().map(UserIdentifier::toString).orElse(null),
                annotation.getSuppressor().map(UserIdentifier::toString).orElse(null),
                annotation.getCustomMessage().orElse(null),
                annotation.getCustomScore().orElse(null),
                annotation.getClassifiers(),
                annotation.getAnnotationLimit().orElse(null),
                change,
                group.getId(),
                before == null ? null : before.calculatePointsForRatingGroup(group).score(),
                before == null ? null : after.calculatePointsForRatingGroup(group).score() - before.calculatePointsForRatingGroup(group).score()
            );
        }
    }

    @Override
    public void execute() throws Exception {
        ProgrammingExercise exercise = ArtemisUtil.findExercise(this.parent.course(), this.exerciseName);
        GradingConfig config = GradingConfig.readFromString(Files.readString(this.configFile), exercise);

        PackedAssessment assessment = this.findAssessment(exercise, config);
        List<AnnotationRow> rows = annotationRows(assessment, config, this.diff, this.review);

        Function<List<AnnotationRow>, String> toText = ShowAssessmentCommand::toTable;
        if (this.diff) {
            String student = assessment.submission().getParticipantIdentifier();
            String assessor = assessment.getAssessor().getLogin();
            var changes = rows.stream()
                .map(row -> new ExportAssessmentsCommand.ExportRow(this.assessmentId, student, assessor, assessment.round(), row))
                .toList();
            var users = ArtemisUtil.describeUsers(this.parent.course(), changes.stream().flatMap(ExportAssessmentsCommand.ExportRow::logins));
            toText = unused -> ExportAssessmentsCommand.toDiff(changes, users);
        }
        this.output.write(rows, AnnotationRow.class, toText);
    }

    static List<AnnotationRow> annotationRows(PackedAssessment assessment, GradingConfig config, boolean diff, boolean review)
        throws ArtemisNetworkException, AnnotationMappingException {
        // there is nothing to compare the first round with
        if (diff && !review && assessment.round() == CorrectionRound.FIRST) {
            return List.of();
        }

        Assessment current = assessment.openWithoutLock(config);
        List<Annotation> annotations = current.getAnnotations(true);
        Stream<AnnotationRow> rows;
        if (!diff) {
            rows = annotations.stream().map(annotation -> AnnotationRow.of(annotation, null, null, null));
        } else if (review) {
            // a review can only suppress annotations, everything else is the state of the second round
            Assessment unreviewed = openWithoutReview(assessment, config);
            rows = annotations.stream()
                .filter(Annotation::isSuppressed)
                .map(annotation -> AnnotationRow.of(annotation, Change.SUPPRESSED, unreviewed, current));
        } else {
            var firstRound = new ProgrammingSubmissionWithResults(assessment.submission()).getFirstRoundAssessment();
            rows = compare(firstRound.openWithoutLock(config), openWithoutReview(assessment, config));
        }

        return rows.sorted(Comparator.comparing(AnnotationRow::filePath).thenComparingInt(AnnotationRow::startLine)).toList();
    }

    private static Assessment openWithoutReview(PackedAssessment assessment, GradingConfig config)
        throws ArtemisNetworkException, AnnotationMappingException {
        Assessment copy = assessment.openWithoutLock(config);
        copy.getAnnotations(true).forEach(Annotation::unsuppress);
        return copy;
    }

    private static Stream<AnnotationRow> compare(Assessment previous, Assessment current) {
        // the second round starts with a copy of the first round, so the uuids are the same
        Map<String, Annotation> removed = previous.getAnnotations(true).stream()
            .collect(Collectors.toMap(Annotation::getUUID, Function.identity()));

        List<AnnotationRow> rows = new ArrayList<>();
        for (Annotation annotation : current.getAnnotations(true)) {
            Annotation old = removed.remove(annotation.getUUID());
            if (old == null) {
                rows.add(AnnotationRow.of(annotation, Change.ADDED, previous, current));
            } else if (isEdited(old, annotation)) {
                rows.add(AnnotationRow.of(annotation, Change.EDITED, previous, current));
            }
        }

        return Stream.concat(rows.stream(), removed.values().stream().map(annotation -> AnnotationRow.of(annotation, Change.REMOVED, previous, current)));
    }

    private static boolean isEdited(Annotation previous, Annotation current) {
        return !previous.getMistakeType().equals(current.getMistakeType())
            || !previous.getLocation().equals(current.getLocation())
            || !previous.getCustomMessage().equals(current.getCustomMessage())
            || !previous.getCustomScore().equals(current.getCustomScore());
    }

    static Stream<PackedAssessment> manualAssessments(ProgrammingExercise exercise, GradingConfig config) throws ArtemisNetworkException {
        return exercise.fetchAllSubmissions().stream()
            // artemis4j requires the review round for review configs
            .flatMap(submission -> config.isReview()
                ? Stream.of(submission.getReviewAssessment())
                : Stream.of(submission.getFirstRoundAssessment(), submission.getSecondRoundAssessment()))
            .filter(Objects::nonNull);
    }

    private PackedAssessment findAssessment(ProgrammingExercise exercise, GradingConfig config) throws ArtemisNetworkException {
        return manualAssessments(exercise, config)
            .filter(assessment -> assessment.result().id() == this.assessmentId)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Failed to find the assessment %d in '%s'".formatted(this.assessmentId, exercise.getTitle())));
    }

    static String toTable(List<AnnotationRow> rows) {
        String header = ROW_FORMAT.formatted("TYPE", "FILE", "LINES", "SOURCE", "CREATED BY", "SUPPRESSED BY", "MESSAGE", "SCORE");

        return header + rows.stream()
            .map(row -> ROW_FORMAT.formatted(
                row.mistakeType(),
                row.filePath(),
                row.lines(),
                row.source(),
                Objects.toString(row.createdBy(), "-"),
                Objects.toString(row.suppressedBy(), "-"),
                // line breaks would break the table
                Objects.toString(row.customMessage(), "-").replaceAll("\\R", " "),
                Objects.toString(row.customScore(), "-")
            ))
            .collect(Collectors.joining());
    }
}
