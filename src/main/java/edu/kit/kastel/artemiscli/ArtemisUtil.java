package edu.kit.kastel.artemiscli;

import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import edu.kit.kastel.sdq.artemis4j.grading.Course;
import edu.kit.kastel.sdq.artemis4j.grading.Exercise;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class ArtemisUtil {
    private ArtemisUtil() {
    }

    public static Stream<ProgrammingExercise> allProgrammingExercises(Course course) throws ArtemisNetworkException, IllegalStateException {
        return Stream.concat(course.getExams().stream().flatMap(exam -> {
            try {
                return exam.getExerciseGroups().stream();
            } catch (ArtemisNetworkException e) {
                throw new IllegalStateException(e);
            }
        }).flatMap(group -> group.getProgrammingExercises().stream()), course.getProgrammingExercises().stream());
    }

    public static ProgrammingExercise findExercise(Course course, String name) throws ArtemisNetworkException {
        return findExercise(allProgrammingExercises(course), name);
    }

    public static <E extends Exercise> E findExercise(Stream<E> exercises, String name) {
        List<E> available = exercises.toList();

        return available.stream()
            .filter(exercise -> exerciseNames(exercise).contains(name.toLowerCase()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Failed to find exercise with name \"%s\", available: %s"
                .formatted(name, available.stream().map(exercise -> "\"%s\" (%d, \"%s\")".formatted(exercise.getTitle(), exercise.getId(), exercise.getShortName())).toList())));
    }

    private static Set<String> exerciseNames(Exercise exercise) {
        return Stream.of(exercise.getTitle(), "" + exercise.getId(), exercise.getShortName())
            .filter(Objects::nonNull)
            .map(String::toLowerCase)
            .collect(Collectors.toSet());
    }


    /**
     * Maps the logins to the login with the full name. Unknown logins are not included.
     */
    static Map<String, String> describeUsers(Course course, Stream<String> logins) throws ArtemisNetworkException {
        Map<String, String> users = new HashMap<>();
        for (String login : logins.filter(Objects::nonNull).distinct().toList()) {
            course.findUserByLogin(login).ifPresent(user -> {
                String name = Stream.of(user.getFirstName(), user.getLastName()).filter(Objects::nonNull).collect(Collectors.joining(" "));
                users.put(login, describe(login, name));
            });
        }

        return users;
    }

    static String describe(String login, String name) {
        return name == null || name.isBlank() ? login : "%s (%s)".formatted(login, name);
    }

    public static List<ProgrammingExercise> listAllApplyingExercises(Course course, String exerciseName) throws ArtemisNetworkException {
        List<ProgrammingExercise> exercises = new ArrayList<>();
        if (exerciseName == null) {
            exercises.addAll(allProgrammingExercises(course).toList());
        } else {
            exercises.add(findExercise(course, exerciseName));
        }

        return exercises;
    }
}
