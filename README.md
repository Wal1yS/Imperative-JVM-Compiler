# Imperative JVM Compiler

A command-line compiler for **Language I**, a statically typed imperative language. It reads a single UTF-8 source file, checks and optimizes the program, and emits JVM class files. It can also load and run the generated classes in memory.

- [Build and run](#build-and-run)
- [Language features](#language-features)
- [Compiler architecture](#compiler-architecture)
- [Short compilation example](#short-compilation-example)
- [Tests](#tests)

## Build and run

Use **JDK 25** to build and run the compiler with **Apache Maven**. Set `JAVA_HOME` to that JDK and make sure `java` and `mvn` are on `PATH`. Exported classes target **Java 21** and run on Java 21 or later.

From the repository root:

```sh
java -version
mvn -version
mvn clean compile
java -cp target/classes ru.innopolis.Main --run examples/demo_opt.txt
```

Maven resolves ASM and ASM Util **9.7.1**. The build unpacks the ASM runtime classes into `target/classes`, so the commands above use a single classpath entry. [Build configuration](pom.xml)

Use `--run <source-file>` to export and execute the program, or `--compile <source-file>` to export it for a separate JVM launch. A source path without a flag uses run mode.

```sh
java -cp target/classes ru.innopolis.Main --compile examples/demo_opt.txt
java -cp output CompiledProgram
```

Both modes write to `output/`. The report named after the input file contains the source, positioned tokens, original and optimized ASTs, and pass status. `CompiledProgram.class` is the executable class and `CompiledProgram.jvm` is its textual bytecode listing. Record types produce companion class files and listings. Keep the companion classes in the same classpath when launching an exported program. [CLI entry point](src/main/java/ru/innopolis/Main.java)

## Language features

| Area | Supported constructs |
| --- | --- |
| Types and variables | `integer`, `real`, `boolean`, `string`, named types, global and local `var` declarations, and inference from an initializer. Scalar conversions use explicit `as`, as in `total as real`. |
| Expressions and output | Arithmetic, comparisons, Boolean operators, parentheses, routine calls, and `print` with comma-separated values. `print` adds one newline after the values. |
| Arrays and records | Zero-based array indexing, runtime lengths such as `array [items.size] integer`, read-only `.size`, and field access with `.`. Array and record assignments copy references. Elements of a new record array are null until populated. |
| Control flow | `if … then … else … end`, `while … loop … end`, inclusive integer `for i in low .. high loop`, and array-element `for item in items loop`. Both `for` forms support `reverse` and have read-only loop bindings. |
| Routines | Global routines with typed parameters, optional return types, block bodies, `=>` expression bodies, and forward declarations followed by matching definitions. Each program requires a parameterless `main()`. |

## Compiler architecture

```mermaid
flowchart LR
    S["Source"] --> T["Positioned tokens"]
    T --> A["AST"]
    A --> C["Scopes, types and bounds checks"]
    C --> O["Optimized annotated AST"]
    O --> B["JVM class bytes"]
    B --> F["Export and disassembly"]
    B --> R["Optional in-memory execution"]
```

| Stage | What it produces |
| --- | --- |
| Lexing | A handwritten scanner produces a `List<Token>`. Each token carries a source span for diagnostics. [Scanner](src/main/java/ru/innopolis/lexer/Scanner.java) |
| Parsing | Recursive descent builds a `ProgramNode` with declarations, statements, expressions and type syntax. The expression rules encode precedence. [Parser](src/main/java/ru/innopolis/parser/Parser.java) |
| Semantic checks | Three passes resolve names and scopes, check types and routine signatures, then check array indices that can be bounded statically. `SemanticContext` stores symbol bindings and types alongside the AST. [Semantic analyzer](src/main/java/ru/innopolis/semantic/SemanticAnalyzer.java) |
| Optimization | Constant folding replaces evaluable expressions, dead code elimination prunes unreachable branches and tails, and unused-local elimination repeatedly drops eligible declarations until the tree stops changing. [Optimizer pipeline](src/main/java/ru/innopolis/semantic/optimize/OptimizerPipeline.java) |
| JVM generation | The generator visits the optimized AST and uses its annotations to select opcodes, JVM type descriptors, and local slots. ASM builds the program and companion record classes. A generated `main(String[])` bridge calls the source `main()`. [JVM code generator](src/main/java/ru/innopolis/codegen/JVMCodeGenerator.java) |

The **annotated AST** is the intermediate representation. Visitors traverse the tree to check, rewrite or emit it, and the backend generates JVM instructions directly from it. [AST visitor](src/main/java/ru/innopolis/semantic/visitor/ASTVisitor.java) · [Semantic context](src/main/java/ru/innopolis/semantic/context/SemanticContext.java)

## Short compilation example

```text
routine main() is
    var a: array [3] integer
    a[1] := 2 * 3 + 1
    print a[1]
end
```

Save the example as `stages.txt` in the repository root and run it after building:

```sh
java -cp target/classes ru.innopolis.Main --run stages.txt
```

**Program output**

```text
7
```

<details>
<summary>Analysis report and JVM bytecode</summary>

**Tokens, ASTs and semantic status from `output/stages.txt`**

```text
--- TOKENS ---
[ROUTINE at Span[lineNum=1, posBegin=1, posEnd=7]]
[IDENTIFIER 'main' at Span[lineNum=1, posBegin=9, posEnd=12]]
[LPAREN at Span[lineNum=1, posBegin=13, posEnd=13]]
[RPAREN at Span[lineNum=1, posBegin=14, posEnd=14]]
[IS at Span[lineNum=1, posBegin=16, posEnd=17]]
[VAR at Span[lineNum=2, posBegin=5, posEnd=7]]
[IDENTIFIER 'a' at Span[lineNum=2, posBegin=9, posEnd=9]]
[COLON at Span[lineNum=2, posBegin=10, posEnd=10]]
[ARRAY at Span[lineNum=2, posBegin=12, posEnd=16]]
[LBRACKET at Span[lineNum=2, posBegin=18, posEnd=18]]
[INT_LITERAL 3 at Span[lineNum=2, posBegin=19, posEnd=19]]
[RBRACKET at Span[lineNum=2, posBegin=20, posEnd=20]]
[INTEGER at Span[lineNum=2, posBegin=22, posEnd=28]]
[IDENTIFIER 'a' at Span[lineNum=3, posBegin=5, posEnd=5]]
[LBRACKET at Span[lineNum=3, posBegin=6, posEnd=6]]
[INT_LITERAL 1 at Span[lineNum=3, posBegin=7, posEnd=7]]
[RBRACKET at Span[lineNum=3, posBegin=8, posEnd=8]]
[ASSIGN at Span[lineNum=3, posBegin=10, posEnd=11]]
[INT_LITERAL 2 at Span[lineNum=3, posBegin=13, posEnd=13]]
[MULT at Span[lineNum=3, posBegin=15, posEnd=15]]
[INT_LITERAL 3 at Span[lineNum=3, posBegin=17, posEnd=17]]
[PLUS at Span[lineNum=3, posBegin=19, posEnd=19]]
[INT_LITERAL 1 at Span[lineNum=3, posBegin=21, posEnd=21]]
[PRINT at Span[lineNum=4, posBegin=5, posEnd=9]]
[IDENTIFIER 'a' at Span[lineNum=4, posBegin=11, posEnd=11]]
[LBRACKET at Span[lineNum=4, posBegin=12, posEnd=12]]
[INT_LITERAL 1 at Span[lineNum=4, posBegin=13, posEnd=13]]
[RBRACKET at Span[lineNum=4, posBegin=14, posEnd=14]]
[END at Span[lineNum=5, posBegin=1, posEnd=3]]
[EOF at Span[lineNum=6, posBegin=1, posEnd=1]]

--- ORIGINAL AST ---
ProgramNode
\-- RoutineDeclaration: main
    \-- Body
        |-- VariableDeclaration: a : array [3] integer
        |-- Assignment
        |   |-- ArrayAccess
        |   |   |-- VariableReference: a
        |   |   \-- IntLiteral: 1
        |   \-- BinaryExpression: PLUS
        |       |-- BinaryExpression: MULT
        |       |   |-- IntLiteral: 2
        |       |   \-- IntLiteral: 3
        |       \-- IntLiteral: 1
        \-- PrintStatement
            \-- ArrayAccess
                |-- VariableReference: a
                \-- IntLiteral: 1


--- SEMANTIC STATUS ---
Pass 1: Scope & Declarations OK
Pass 2: Types OK
Pass 3: Array Bounds OK
Pass 4: AST Optimizations OK

--- OPTIMIZED AST ---
ProgramNode
\-- RoutineDeclaration: main
    \-- Body
        |-- VariableDeclaration: a : array [3] integer
        |-- Assignment
        |   |-- ArrayAccess
        |   |   |-- VariableReference: a
        |   |   \-- IntLiteral: 1
        |   \-- IntLiteral: 7
        \-- PrintStatement
            \-- ArrayAccess
                |-- VariableReference: a
                \-- IntLiteral: 1

```

**Source `main()` in `output/CompiledProgram.jvm`**

```text
  public static main()V
    ICONST_3
    NEWARRAY T_INT
    ASTORE 0
    ALOAD 0
    ICONST_1
    BIPUSH 7
    IASTORE
    GETSTATIC java/lang/System.out : Ljava/io/PrintStream;
    ALOAD 0
    ICONST_1
    IALOAD
    INVOKEVIRTUAL java/io/PrintStream.print (I)V
    GETSTATIC java/lang/System.out : Ljava/io/PrintStream;
    INVOKEVIRTUAL java/io/PrintStream.println ()V
    RETURN
    MAXSTACK = 3
    MAXLOCALS = 1
```

</details>

These independent edits illustrate where errors are detected.

| Edit | Stage | Diagnostic excerpt |
| --- | --- | --- |
| Replace `+` with `@`. | Scanner | `Unexpected character '@' at line 3:19` |
| Remove `]` from `print a[1]`. | Parser | `Expected ']' after arrays index` |
| Change the print to `print b[1]`. | Scope checking | `Undeclared identifier 'b'` |
| Change the right-hand side to `"7"`. | Type checking | `cannot assign string to integer` |
| Change the assignment target to `a[3]`. | Static bounds checking | `index is 3, array size is 3 (valid indices are 0..2)` |
| Declare `var i is 3` before the print and use `print a[i]`. | JVM execution | `ArrayIndexOutOfBoundsException: Index 3 out of bounds for length 3` |

The semantic analyzer can collect several errors within one pass. A failed pass stops compilation before the next stage. Indices whose bounds remain unknown at compile time are checked by the JVM when it executes the array instruction.

## Tests

After `mvn compile`, run the standalone test suites from the repository root:

```sh
java -cp target/classes ru.innopolis.SemanticTestRunner
java -cp target/classes ru.innopolis.BytecodeTestRunner
java -cp target/classes ru.innopolis.CodegenPerson1TestRunner
```

The suites cover semantic checks, AST optimizations, JVM generation and execution. [Source fixtures](examples/) · [MIT license](LICENSE)
