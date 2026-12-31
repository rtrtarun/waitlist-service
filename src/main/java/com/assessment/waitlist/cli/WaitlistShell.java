package com.assessment.waitlist.cli;

import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * An interactive console for one offering, in memory. It reads one command per line, so a file of commands also
 * works ({@code java -jar course-waitlist.jar shell < script.txt}). It has no tokens and no access control: it is a
 * tool for one person on their own computer, not a server.
 *
 * <p>This class only reads commands and prints results. All rules are in {@link InMemoryCourseOfferingService}.
 */
public final class WaitlistShell {
    static final String HELP = String.join(System.lineSeparator(),
            "Commands:",
            "  learner <id> [COURSE,COURSE]  Add a learner, or replace the completed courses of a learner.",
            "  enroll <id>                   Enroll a learner, or add the learner to the waitlist.",
            "  drop <id>                     Remove a learner. A free seat goes to the next eligible learner.",
            "  status <id>                   Show the state and waitlist position of a learner.",
            "  show                          Show the offering: capacity, enrolled learners, waitlist.",
            "  fill                          Give open seats to eligible waitlisted learners, in queue order.",
            "  capacity <n>                  Change the capacity. An increase fills the new seats.",
            "  help                          Show this text.",
            "  quit                          Stop.",
            "Lines that start with # are comments.");

    private WaitlistShell() {}

    /**
     * Runs the console until {@code quit} or the end of the input.
     *
     * @param options {@code --offering ID}, {@code --capacity N}, {@code --prereq COURSE[,COURSE]}
     * @param interactive true to print a prompt before each line
     * @return the exit code: 0, or 2 for invalid options
     */
    public static int run(String[] options, Reader in, PrintStream out, boolean interactive) {
        OfferingConfig config;
        try {
            config = parseOptions(options);
        } catch (IllegalArgumentException e) {
            out.println(e.getMessage());
            out.println("Options: --offering ID  --capacity N  --prereq COURSE[,COURSE]");
            return 2;
        }
        InMemoryLearnerDirectory learners = new InMemoryLearnerDirectory();
        InMemoryCourseOfferingService offering = new InMemoryCourseOfferingService(config, learners);
        out.println("Offering " + config.offeringId() + ", capacity " + config.capacity() + ", prerequisites "
                + (config.prerequisites().isEmpty() ? "none" : String.join(",", config.prerequisites()))
                + ". Type help for the commands.");
        BufferedReader reader = new BufferedReader(in);
        try {
            while (true) {
                if (interactive) {
                    out.print("> ");
                    out.flush();
                }
                String line = reader.readLine();
                if (line == null) {
                    return 0;
                }
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (!execute(line.split("\\s+"), offering, learners, out)) {
                    return 0;
                }
            }
        } catch (IOException e) {
            out.println("Cannot read input: " + e.getClass().getSimpleName());
            return 1;
        }
    }

    /** Runs one command. Returns false for {@code quit}. */
    static boolean execute(String[] words, InMemoryCourseOfferingService offering, InMemoryLearnerDirectory learners,
                           PrintStream out) {
        String command = words[0].toLowerCase(java.util.Locale.ROOT);
        try {
            switch (command) {
                case "quit", "exit" -> {
                    return false;
                }
                case "help" -> out.println(HELP);
                case "learner" -> {
                    requireArgs(words, 2, 3, "learner <id> [COURSE,COURSE]");
                    Set<String> courses = words.length == 3 ? courses(words[2]) : Set.of();
                    var learner = learners.findLearner(words[1]).isPresent()
                            ? learners.updateCompletedCourses(words[1], courses)
                            : learners.registerLearner(words[1], courses);
                    out.println(learner.learnerId() + ": completed courses "
                            + (learner.completedCourses().isEmpty() ? "none" : String.join(",",
                            learner.completedCourses().stream().sorted().toList())));
                }
                case "enroll" -> {
                    requireArgs(words, 2, 2, "enroll <id>");
                    out.println(describe(offering.enroll(words[1])));
                }
                case "drop" -> {
                    requireArgs(words, 2, 2, "drop <id>");
                    out.println(describe(offering.drop(words[1])));
                }
                case "status" -> {
                    requireArgs(words, 2, 2, "status <id>");
                    out.println(describe(offering.statusOf(words[1])));
                }
                case "show" -> {
                    requireArgs(words, 1, 1, "show");
                    out.println(describe(offering.getSnapshot()));
                }
                case "fill" -> {
                    requireArgs(words, 1, 1, "fill");
                    out.println(describe(offering.fillOpenSeats()));
                }
                case "capacity" -> {
                    requireArgs(words, 2, 2, "capacity <n>");
                    out.println(describe(offering.changeCapacity(number(words[1]))));
                }
                default -> out.println("Unknown command: " + words[0] + ". Type help for the commands.");
            }
        } catch (IllegalArgumentException e) {
            out.println(e.getMessage());
        }
        return true;
    }

    static String describe(EnrollResult r) {
        String text = r.learnerId() + ": " + r.status() + ". " + r.reason();
        return r.waitlistPosition().map(p -> text + " Waitlist position " + p + ".").orElse(text);
    }

    static String describe(DropResult r) {
        String text = r.learnerId() + ": " + r.status() + ". " + r.reason();
        return r.skippedLearnerIds().isEmpty() ? text
                : text + " Skipped (not eligible now, kept in place): " + String.join(", ", r.skippedLearnerIds()) + ".";
    }

    static String describe(RegistrationStatus s) {
        String text = s.learnerId() + ": " + s.state() + ".";
        return s.waitlistPosition().map(p -> text + " Waitlist position " + p + ".").orElse(text);
    }

    static String describe(OfferingSnapshot s) {
        return s.offeringId() + ": capacity " + s.capacity() + ", " + s.availableSeats() + " open"
                + System.lineSeparator() + "  enrolled: " + list(s.enrolledIds())
                + System.lineSeparator() + "  waitlist: " + list(s.waitlistIds());
    }

    static String describe(PromotionResult r) {
        String text = "Promoted: " + list(r.promotedLearnerIds()) + ". Open seats: " + r.availableSeats() + ".";
        return r.skippedLearnerIds().isEmpty() ? text
                : text + " Skipped (not eligible now, kept in place): " + String.join(", ", r.skippedLearnerIds()) + ".";
    }

    static String describe(CapacityResult r) {
        String text = r.status() + ". " + r.reason();
        if (!r.promotedLearnerIds().isEmpty()) {
            text += " Promoted: " + String.join(", ", r.promotedLearnerIds()) + ".";
        }
        return text;
    }

    static OfferingConfig parseOptions(String[] options) {
        String offeringId = "CS201";
        int capacity = 2;
        Set<String> prereqs = Set.of();
        for (int i = 0; i < options.length; i++) {
            String name = options[i];
            if (i + 1 >= options.length) {
                throw new IllegalArgumentException("Option " + name + " needs a value.");
            }
            String value = options[++i];
            switch (name) {
                case "--offering" -> offeringId = value;
                case "--capacity" -> capacity = number(value);
                case "--prereq" -> prereqs = courses(value);
                default -> throw new IllegalArgumentException("Unknown option: " + name);
            }
        }
        return new OfferingConfig(offeringId, capacity, prereqs);
    }

    private static void requireArgs(String[] words, int min, int max, String usage) {
        if (words.length < min || words.length > max) {
            throw new IllegalArgumentException("Usage: " + usage);
        }
    }

    private static int number(String value) {
        if (!value.matches("[0-9]{1,6}")) {
            throw new IllegalArgumentException("Not a number: " + value);
        }
        return Integer.parseInt(value);
    }

    private static Set<String> courses(String value) {
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(value.split(",")).map(String::strip).filter(c -> !c.isEmpty()).forEach(result::add);
        return Set.copyOf(result);
    }

    private static String list(List<String> ids) {
        return ids.isEmpty() ? "(none)" : String.join(", ", ids);
    }
}
