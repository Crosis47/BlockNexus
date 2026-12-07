package com.example.blocknexus;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Stream;

final class CommandSyntax {
    interface Subcommand {
        String name();
        List<String> arguments();

        default List<String> aliases() {
            return List.of();
        }

        default String token() {
            return normalize(name()).replace('_', '-');
        }

        default Stream<String> names() {
            return Stream.concat(Stream.of(token()), aliases().stream());
        }

        default Stream<String> usage(String command) {
            String prefix = "/" + command + " " + token();
            return arguments().stream().map(args -> args.isEmpty() ? prefix : prefix + " " + args);
        }
    }

    private CommandSyntax() {}

    static String normalize(String input) {
        return input == null ? "" : input.toLowerCase(Locale.ROOT);
    }

    static <T extends Subcommand> T find(T[] commands, String input) {
        String token = normalize(input);
        return Arrays.stream(commands).filter(command -> command.names().anyMatch(token::equals)).findFirst().orElse(null);
    }

    static <T extends Subcommand> List<String> complete(T[] commands, Predicate<T> allowed, String prefix) {
        return filterPrefix(Arrays.stream(commands).filter(allowed).flatMap(Subcommand::names).toList(), prefix);
    }

    static List<String> filterPrefix(Collection<String> choices, String prefix) {
        String needle = normalize(prefix);
        return choices.stream().filter(Objects::nonNull).filter(choice -> normalize(choice).startsWith(needle))
            .sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }
}
