package ru.innopolis;

import ru.innopolis.codegen.JVMCodeGenerator;
import ru.innopolis.lexer.LexicalException;
import ru.innopolis.lexer.Scanner;
import ru.innopolis.parser.Parser;
import ru.innopolis.runtime.BytecodeClassLoader;
import ru.innopolis.semantic.SemanticAnalyzer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class BytecodeTestRunner {
    private static final List<String> EXPECTED = List.of(
            "Hello, Compilers Team! Project version: 1",
            "true as integer is: 1\n1 as boolean is: true\n7 / 2 in real is: 3.5\n3.5 as integer is: 4",
            "Global x is: 100\nOuter x is: 42\nInner x is: 67\nOuter x is still: 42",
            "7th Fibonacci number is: 13",
            "7th Fibonacci number is: 13",
            "Starting engine test...\nT-minus: 5\nT-minus: 4\nT-minus: 3\nT-minus: 2\nT-minus: 1\nTest complete!",
            "Sorted array smallest element is: 12\nSorted array largest element is: 64",
            "GCD of 48 and 18 is: 6",
            "Square of index 5 is: 25\nSquare of index 9 is: 81",
            "Max of 4 elements is: 42\nMax of 6 elements is: 99",
            "1\n4\n9\n16\n25",
            "Total grade points: 177",
            "Average of student 101 is: 83.75",
            "Squared length is: 25",
            "Initial boxA capacity: 10\nFinal boxA capacity after modifying boxB: 50");

    public static void main(String[] args) throws Exception {
        Path examples = Path.of(args.length == 0 ? "examples" : args[0]);
        int passed = 0;
        for (int i = 0; i < EXPECTED.size(); i++) {
            Path file = examples.resolve((i + 1) + ".txt");
            try {
                checkOutput(Files.readString(file), EXPECTED.get(i));
                System.out.println("[PASS] " + file);
                passed++;
            } catch (Exception | AssertionError | LinkageError e) {
                System.err.println("[FAIL] " + file);
                e.printStackTrace(System.err);
            }
        }
        System.out.println("Benchmarks passed: " + passed + "/" + EXPECTED.size());
        if (passed != EXPECTED.size()) throw new AssertionError("Benchmark failures");

        checkOutput("""
                routine main() is
                    var flags: array [2] boolean
                    var weights: array [2] real
                    var names: array [2] string
                    var alias is flags
                    alias[0] := true
                    weights[1] := 2.5
                    names[1] := "ok"
                    print flags[0], " ", flags[1], " ", weights[1], " ", names[1]
                end
                """, "true false 2.5 ok");
        checkOutput("""
                routine check(n: integer) is
                    type Chunk is record
                        var length: integer is n
                        var data: array [length] array [2] real
                    end
                    var a: Chunk
                    var b: Chunk
                    a.data[n - 1][1] := 4.5
                    print a.data.size, " ", a.data[n - 1][1], " ", b.data[n - 1][1]
                end
                routine main() is check(3) end
                """, "3 4.5 0.0");
        checkOutput("""
                routine flag(n: integer): boolean => n as boolean
                routine main() is print flag(0), " ", flag(1) end
                """, "false true");
        for (String expression : List.of("2 as boolean", "flag(-1)", "flag(2147483647)")) {
            String source = "routine flag(n: integer): boolean => n as boolean\n"
                    + "routine main() is var unused is " + expression + " end";
            try {
                execute(source);
                throw new AssertionError("Expected runtime error for " + expression);
            } catch (InvocationTargetException e) {
                if (!(e.getCause() instanceof IllegalArgumentException error)
                        || !"integer as boolean requires 0 or 1".equals(error.getMessage())) throw e;
            }
        }
        System.out.println("[PASS] Typed arrays, aliases and checked boolean conversions");

        checkLexicalError("routine main() is print 42 @ end", "Unexpected character '@' at line 1:28");
        checkLexicalError("routine main() is end\r\n  \"unfinished\r\n", "Unterminated string at line 2:3");
        checkLexicalError("routine main() is end\r\n  /* unfinished\r\n", "Unterminated block comment at line 2:3");
        System.out.println("[PASS] Lexical errors stop compilation at their source location");

        checkOutput("""
                type T is integer
                type Number is integer
                routine echo(value: T): T
                routine main() is
                    var x: T is 42
                    var T is true
                    print echo(x), T
                    if T then
                        var before: Number is 7
                        type Number is boolean
                        var after: Number is false
                        print before, after
                    end
                end
                routine echo(value: T): T => value
                """, "42true\n7false");
        System.out.println("[PASS] Type references retain their binding when names are shadowed");

        checkOutput("""
                type T is integer
                routine echo(T: integer): T => T
                routine main() is print echo(42) end
                """, "42");
        System.out.println("[PASS] A parameter can share the return type's name");

        checkOutput("""
                type T is integer
                routine build(T: integer): array [T] T
                routine direct(n: integer): array [n] integer is
                    var values: array [n] integer
                    return values
                end
                routine main() is
                    var first is direct(3)
                    var second is build(4)
                    print first.size, " ", second.size
                end
                routine build(T: integer): array [T] T is
                    var values: array [T] integer
                    return values
                end
                """, "3 4");
        System.out.println("[PASS] Array return sizes can refer to routine parameters");
        checkOutput("""
                routine echo(n: integer, a: array [n + 1] integer): array [n + 1] integer
                routine main() is
                    var source: array [3] integer
                    var result is echo(2, source)
                    print result.size
                end
                routine echo(count: integer, values: array [count + 1] integer): array [count + 1] integer => values
                """, "3");
        checkOutput("""
                type T is integer
                var grid: array [2] array [3] string
                routine echo(T: integer, x: T): T => x
                routine main() is
                    var words: array [2] string
                    print words[0] = "", " ", grid[1][2] = "", " ", echo(0, 42)
                end
                """, "true true 42");
        for (int size : List.of(0, -1)) {
            checkArrayError("""
                    routine f(n: integer) is var a: array [2] array [n] real end
                    routine main() is f(%d) end
                    """.formatted(size), "Array size must be positive");
        }
        checkArrayError("""
                routine build(n: integer): array [n] integer is
                    var a: array [1] integer
                    return a
                end
                routine main() is build(3) end
                """, "Return array size mismatch at dimension 1");
        checkArrayError("""
                routine pass(n: integer, m: integer, a: array [2] array [m] integer): array [2] array [n] integer => a
                routine caller(m: integer) is
                    var matrix: array [2] array [m] integer
                    pass(4, m, matrix)
                end
                routine main() is caller(3) end
                """, "Return array size mismatch at dimension 2");
        checkArrayError("""
                routine take(n: integer, a: array [n] integer)
                routine main() is
                    var small: array [2] integer
                    take(3, small)
                end
                routine take(n: integer, a: array [n] integer) is print a[0] end
                """, "Argument 'a' array size mismatch at dimension 1");
        checkArrayError("""
                routine build(n: integer): array integer is
                    var a: array [n] integer
                    return a
                end
                routine main() is
                    var destination: array [3] integer
                    destination := build(2)
                end
                """, "Assignment array size mismatch at dimension 1");
        checkArrayError("""
                routine build(n: integer): array integer is
                    var a: array [n] integer
                    return a
                end
                routine main() is var destination: array [3] integer is build(2) end
                """, "Initializer array size mismatch at dimension 1");
        checkOutput("""
                routine take(n: integer, a: array [n] integer) is print a.size end
                routine check(n: integer) is
                    var destination: array [n] integer
                    var source: array [n] integer
                    n := n + 1
                    destination := source
                    take(n - 1, destination)
                end
                routine main() is check(3) end
                """, "3");
        checkArrayError("""
                routine check(n: integer) is
                    type Box is record var values: array [n] integer end
                    var box: Box
                    var small: array [n - 1] integer
                    box.values := small
                end
                routine main() is check(3) end
                """, "Assignment array size mismatch at dimension 1");
        checkArrayError("""
                routine check(n: integer) is
                    var matrix: array [2] array [n] integer
                    var small: array [n - 1] integer
                    matrix[0] := small
                end
                routine main() is check(3) end
                """, "Assignment array size mismatch at dimension 1");
        System.out.println("[PASS] String defaults, signature type names and runtime array dimensions");

        checkOutput("""
                var evaluations is 0
                routine width(): integer is
                    evaluations := evaluations + 1
                    return 2
                end
                routine init(): array integer
                var a: array [width()] integer is init()
                routine init(): array integer is
                    var b: array [2] integer
                    a := b
                    return a
                end
                routine main() is print evaluations, " ", a.size end
                """, "1 2");
        checkEmptyArrayParameter();
        System.out.println("[PASS] Array assignments use declared dimensions without requiring a previous row");

        checkOutput("""
                routine main() is
                    var n is 42
                    type Row is array [1 + n * 0] integer
                    type Box is record var value is n * 0; var items: Row end
                    var a: Row
                    var box: Box
                    print a.size, " ", box.value, " ", box.items.size
                end
                """, "1 0 1");
        System.out.println("[PASS] Optimized array bounds and field defaults survive unused-local removal");

        checkOutput("""
                routine main() is
                    var x is 2
                    print -(x + 1) * 2, " ", not (x = 1), " ", +(-(x)) as real
                end
                """, "-6 true -2.0");
        System.out.println("[PASS] Unary operators accept grouped operands and retain precedence");

        checkMatrixParameters();
        checkRecordArrayDefaults();
    }

    private static void checkMatrixParameters() throws Exception {
        checkOutput("""
                routine width(a: array [] array [] integer): integer => a[0].size
                routine replace(n: integer, a: array [] array [n] integer) is
                    var row: array [n] integer
                    row[0] := 42
                    a[0] := row
                end
                routine main() is
                    var a: array [2] array [3] integer
                    replace(3, a)
                    print width(a), " ", a[0][0]
                end
                """, "3 42");
        checkArrayError("""
                routine width(n: integer, a: array [] array [n] integer) is print a[0].size end
                routine main() is var a: array [2] array [3] integer; width(4, a) end
                """, "Argument 'a' array size mismatch at dimension 2");
        checkArrayError("""
                routine replace(a: array [] array [] integer) is
                    var shortRow: array [2] integer
                    a[0] := shortRow
                end
                routine main() is var a: array [2] array [3] integer; replace(a) end
                """, "Assignment array size mismatch at dimension 1");
        System.out.println("[PASS] Open matrix parameters accept fixed matrices and preserve row sizes");
    }

    private static void checkRecordArrayDefaults() throws Exception {
        checkOutput("""
                var calls is 0
                routine next(): integer is calls := calls + 1; return calls end
                type R is record var value: integer is next() end
                var a: array [2] R
                routine main() is
                    print a[0].value, " ", a[1].value
                    a[0].value := 10
                    print a[0].value, " ", a[1].value, " ", calls
                end
                """, "1 2\n10 2 2");
        checkOutput("""
                routine build(seed: integer) is
                    type R is record var value is seed end
                    type Box is record var grid: array [2] array [2] R end
                    var b: Box
                    b.grid[0][0].value := 1
                    print b.grid[0][0].value, " ", b.grid[0][1].value, " ", b.grid[1][0].value
                end
                routine main() is build(7) end
                """, "1 7 7");
        System.out.println("[PASS] Arrays construct a separate initialized record for each element");
    }

    private static void checkEmptyArrayParameter() throws Exception {
        var replace = loadProgram("""
                routine replace(n: integer, m: integer, a: array array [n] integer,
                        b: array array [m] integer): integer is
                    n := n + 1
                    a := b
                    return a.size
                end
                routine main() is end
                """).getMethod("replace", int.class, int.class, int[][].class, int[][].class);
        int[][] empty = new int[0][];
        Object result = replace.invoke(null, 3, 3, empty, new int[][]{{1, 2, 3}});
        if (!Integer.valueOf(1).equals(result)) {
            throw new AssertionError("Expected the replacement array to have one row, got " + result);
        }
        try {
            replace.invoke(null, 3, 2, empty, new int[][]{{1, 2}});
            throw new AssertionError("Expected a size mismatch for the inner dimension");
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalArgumentException error)
                    || !"Assignment array size mismatch at dimension 2".equals(error.getMessage())) throw e;
        }
    }

    private static void checkArrayError(String source, String expected) throws Exception {
        try {
            execute(source);
            throw new AssertionError("Expected runtime error: " + expected);
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof IllegalArgumentException error)
                    || !expected.equals(error.getMessage())) throw e;
        }
    }

    private static void checkLexicalError(String source, String expected) {
        try {
            new Scanner(source).scanTokens();
            throw new AssertionError("Expected lexical error: " + expected);
        } catch (LexicalException error) {
            if (!expected.equals(error.getMessage())) {
                throw new AssertionError("Expected " + expected + ", got " + error.getMessage(), error);
            }
        }
    }

    private static void checkOutput(String source, String expected) throws Exception {
        String actual = execute(source);
        if (!actual.equals(expected + "\n")) {
            throw new AssertionError("Expected:\n" + expected + "\nActual:\n" + actual);
        }
    }

    private static Class<?> loadProgram(String source) throws Exception {
        var program = new Parser(new Scanner(source).scanTokens()).parseProgram();
        var analysis = SemanticAnalyzer.analyze(program);
        if (!analysis.isSuccess()) throw new AssertionError(analysis.getErrors());
        String name = "CompiledProgram";
        var loader = new BytecodeClassLoader();
        loader.addClasses(JVMCodeGenerator.compile(analysis, name));
        return loader.loadClass(name);
    }

    private static String execute(String source) throws Exception {
        var main = loadProgram(source).getMethod("main", String[].class);
        var output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try (var capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            main.invoke(null, (Object) new String[0]);
        } finally {
            System.setOut(original);
        }
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
