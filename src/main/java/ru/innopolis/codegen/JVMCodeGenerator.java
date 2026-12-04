package ru.innopolis.codegen;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import ru.innopolis.ast.Declaration;
import ru.innopolis.ast.ProgramNode;
import ru.innopolis.ast.declaration.ParameterNode;
import ru.innopolis.ast.declaration.RoutineDeclarationNode;
import ru.innopolis.ast.declaration.TypeDeclarationNode;
import ru.innopolis.ast.declaration.VariableDeclarationNode;
import ru.innopolis.ast.expression.*;
import ru.innopolis.ast.statement.*;
import ru.innopolis.ast.type.ArrayTypeNode;
import ru.innopolis.ast.type.NamedTypeNode;
import ru.innopolis.ast.type.PrimitiveTypeNode;
import ru.innopolis.ast.type.RecordTypeNode;
import ru.innopolis.codegen.context.CodegenContext;
import ru.innopolis.codegen.context.LocalVariableIndexManager;
import ru.innopolis.codegen.type.JVMTypeMapper;
import ru.innopolis.lexer.TokenType;
import ru.innopolis.semantic.AnalysisResult;
import ru.innopolis.semantic.symbol.Symbol;
import ru.innopolis.semantic.symbol.VariableSymbol;
import ru.innopolis.semantic.type.*;
import ru.innopolis.semantic.visitor.ASTVisitor;
import ru.innopolis.semantic.visitor.BaseASTVisitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.IntConsumer;

public class JVMCodeGenerator implements ASTVisitor<Void, CodegenContext> {
    private final Map<RecordType, List<Symbol>> constructorParameters = new HashMap<>();
    private final Map<Symbol, RecordType> constructorFields = new HashMap<>();

    private final Map<Symbol, List<Integer>> globalArrayDimensions = new HashMap<>();
    private final Map<Symbol, List<Integer>> parameterDimensionSlots = new HashMap<>();
    private List<Integer> returnDimensionSlots = List.of();

    /** Создаёт ASM ClassWriter с автоматическим расчётом кадров стека и максимального размера стека. */
    private ClassWriter newClassWriter(CodegenContext context) {
        String recordPrefix = context.getProgramClassName() + "$Record_";
        return new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            /** Определяет общий суперкласс, учитывая сгенерированные записи, которые загрузчик ASM ещё не видит. */
            @Override
            protected String getCommonSuperClass(String first, String second) {
                // Generated records extend Object and are not yet available to ASM's loader.
                if (first.startsWith(recordPrefix) || second.startsWith(recordPrefix)) return "java/lang/Object";
                return super.getCommonSuperClass(first, second);
            }
        };
    }

    /** Генерирует JVM-класс записи, его поля и конструктор, который заполняет поля. */
    private void generateRecord(RecordType record, RecordTypeNode declaration, CodegenContext context) {
        String program = context.getProgramClassName();
        String owner = JVMTypeMapper.toInternalName(record, program);
        ClassWriter writer = newClassWriter(context);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, owner, null, "java/lang/Object", null);
        record.getFields().forEach((name, type) -> writer.visitField(Opcodes.ACC_PUBLIC, name,
                JVMTypeMapper.toDescriptor(type, program), null, null).visitEnd());

        List<Symbol> parameters = recordParameters(record, context);
        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", constructorDescriptor(parameters, context), null, null);
        LocalVariableIndexManager locals = new LocalVariableIndexManager(1);
        for (Symbol parameter : parameters) locals.allocateSlot(parameter, context.getSymbolType(parameter));
        context.setLocalIndexManager(locals);
        context.setCurrentMethodVisitor(mv);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        for (VariableDeclarationNode field : declaration.getFields()) {
            Type type = record.getField(field.getName());
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            Expression initializer = context.getSemanticContext().getOptimizedExpression(field.getInitializer());
            if (initializer == null) emitDefaultValue(type, context);
            else emitCheckedArrayValue(field.getType() == null ? null : type,
                    () -> initializer.accept(this, context), null, "Initializer", context);
            mv.visitFieldInsn(Opcodes.PUTFIELD, owner, field.getName(), JVMTypeMapper.toDescriptor(type, program));
            constructorFields.put(context.getSemanticContext().getDeclaredSymbol(field), record);
        }
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        writer.visitEnd();
        context.addGeneratedClass(owner, writer.toByteArray());
        constructorFields.clear();
        context.setLocalIndexManager(null);
        context.setCurrentMethodVisitor(null);
    }

    // Local record declarations may use enclosing variables in initializers or array bounds.
    /** Собирает внешние переменные, которые нужно передать конструктору, включая зависимости вложенных записей. */
    private List<Symbol> recordParameters(RecordType record, CodegenContext context) {
        if (constructorParameters.containsKey(record)) return constructorParameters.get(record);
        Set<Symbol> parameters = new LinkedHashSet<>();
        var declaration = context.getSemanticContext().getRecords().get(record);
        BaseASTVisitor<Void, Void> references = new BaseASTVisitor<>() {
            /** Добавляет неглобальную переменную, на которую ссылается выражение. */
            @Override
            public Void visit(VariableReferenceNode reference, Void unused) {
                Symbol symbol = context.getResolvedSymbol(reference);
                if (!context.isGlobalVariable(symbol)) parameters.add(symbol);
                return null;
            }
        };
        for (VariableDeclarationNode field : declaration.getFields()) {
            Expression initializer = context.getSemanticContext().getOptimizedExpression(field.getInitializer());
            if (initializer != null) {
                initializer.accept(references, null);
            }
            Type type = record.getField(field.getName());
            while (type instanceof ArrayType array && (initializer == null || field.getType() != null)) {
                if (array.isSized() && array.getSize() == null) {
                    context.getSemanticContext().getOptimizedExpression(array.getSizeExpression()).accept(references, null);
                }
                type = array.getElementType();
            }
            if (initializer == null && type instanceof RecordType nested) {
                parameters.addAll(recordParameters(nested, context));
            }
        }
        for (VariableDeclarationNode field : declaration.getFields()) {
            parameters.remove(context.getSemanticContext().getDeclaredSymbol(field));
        }
        List<Symbol> result = List.copyOf(parameters);
        constructorParameters.put(record, result);
        return result;
    }

    /** Формирует JVM-дескриптор конструктора из типов его параметров. */
    private String constructorDescriptor(List<Symbol> parameters, CodegenContext context) {
        return JVMTypeMapper.toMethodDescriptor(parameters.stream().map(context::getSymbolType).toList(),
                VoidType.INSTANCE, context.getProgramClassName());
    }

    /** Принимает результат успешного семантического анализа и возвращает байткод каждого сгенерированного класса. */
    public static Map<String, byte[]> compile(AnalysisResult analysisResult, String programClassName) {
        if (!analysisResult.isSuccess()) {
            throw new IllegalArgumentException("Cannot generate bytecode for a program with semantic errors.");
        }

        CodegenContext context = new CodegenContext(programClassName, analysisResult.getContext());
        JVMCodeGenerator generator = new JVMCodeGenerator();
        analysisResult.getProgram().accept(generator, context);
        return context.getGeneratedClasses();
    }

    /** Создаёт основной JVM-класс и запускает генерацию записей, глобальных переменных и подпрограмм. */
    @Override
    public Void visit(ProgramNode node, CodegenContext context) {
        ClassWriter cw = newClassWriter(context);
        context.setCurrentClassWriter(cw);

        String internalClassName = context.getProgramClassName();
        cw.visit(Opcodes.V21,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                internalClassName,
                null,
                "java/lang/Object",
                null);

        // 1.1 Generate default constructor <init>()V
        generateDefaultConstructor(cw);

        // 1.2 Pre-scan and register all routines and global variables
        List<VariableDeclarationNode> globalVars = new ArrayList<>();
        List<RoutineDeclarationNode> routines = new ArrayList<>();

        for (Declaration decl : node.getDeclarations()) {
            if (decl instanceof VariableDeclarationNode varDecl) {
                globalVars.add(varDecl);
                Symbol sym = context.getSemanticContext().getDeclaredSymbol(varDecl);
                if (sym instanceof VariableSymbol varSym) {
                    Type type = context.getSymbolType(varSym);
                    context.registerGlobalVariable(varSym, varDecl.getName());
                    String desc = JVMTypeMapper.toDescriptor(type, internalClassName);
                    cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, varDecl.getName(), desc, null, null).visitEnd();
                    if (varDecl.getType() != null) registerGlobalArrayDimensions(varSym, type, cw);
                }
            } else if (decl instanceof RoutineDeclarationNode routineDecl) {
                routines.add(routineDecl);
                registerRoutineSignature(routineDecl, context);
            }
        }

        context.getSemanticContext().getRecords().forEach((record, fields) -> generateRecord(record, fields, context));
        // 1.3 Generate static initializer <clinit>()V for global variables
        generateStaticInitializer(globalVars, context);

        // 1.4 Generate standard JVM entry point public static void main(String[] args)
        generateMainEntryPoint(context);

        // 1.5 Visit all routine declarations
        for (RoutineDeclarationNode routine : routines) {
            routine.accept(this, context);
        }

        cw.visitEnd();
        context.addGeneratedClass(internalClassName, cw.toByteArray());
        return null;
    }

    /** Добавляет конструктор основного класса, который вызывает конструктор Object. */
    private void generateDefaultConstructor(ClassWriter cw) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** Регистрирует JVM-дескриптор подпрограммы по типам параметров и возвращаемого значения. */
    private void registerRoutineSignature(RoutineDeclarationNode routine, CodegenContext context) {
        if (routine.isForwardDeclaration()) return;
        List<Type> paramTypes = new ArrayList<>();
        for (ParameterNode p : routine.getParameters()) {
            Symbol sym = context.getSemanticContext().getDeclaredSymbol(p);
            paramTypes.add(context.getSymbolType(sym));
        }

        Type retType = context.getSymbolType(context.getSemanticContext().getDeclaredSymbol(routine));

        String descriptor = JVMTypeMapper.toMethodDescriptor(paramTypes, retType, context.getProgramClassName());
        context.registerRoutineDescriptor(routine.getName(), descriptor);
    }

    /** Добавляет служебные статические поля для хранения динамических размеров глобального массива. */
    private void registerGlobalArrayDimensions(Symbol symbol, Type type, ClassWriter writer) {
        List<Integer> dynamicDimensions = new ArrayList<>();
        int depth = 0;
        for (Type component = type; component instanceof ArrayType array; component = array.getElementType(), depth++) {
            if (array.isSized() && array.getSize() == null) {
                dynamicDimensions.add(depth);
                writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                        globalDimensionField(symbol, depth), "I", null, null).visitEnd();
            }
        }
        if (!dynamicDimensions.isEmpty()) globalArrayDimensions.put(symbol, dynamicDimensions);
    }

    /** Формирует имя служебного поля для заданного измерения глобального массива. */
    private String globalDimensionField(Symbol symbol, int depth) {
        return "$arraySize$" + symbol.getName() + "$" + depth;
    }

    /** Генерирует статический инициализатор, который присваивает начальные значения глобальным переменным. */
    private void generateStaticInitializer(List<VariableDeclarationNode> globalVars, CodegenContext context) {
        if (globalVars.isEmpty()) return;

        ClassWriter cw = context.getCurrentClassWriter();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        mv.visitCode();
        context.setCurrentMethodVisitor(mv);

        context.setLocalIndexManager(new LocalVariableIndexManager());
        for (VariableDeclarationNode varDecl : globalVars) {
            Symbol sym = context.getSemanticContext().getDeclaredSymbol(varDecl);
            Type type = context.getSymbolType(sym); // Why
            String desc = JVMTypeMapper.toDescriptor(type, context.getProgramClassName());

            if (globalArrayDimensions.containsKey(sym)) {
                emitGlobalArray(varDecl, sym, (ArrayType) type, context);
            } else if (varDecl.getInitializer() != null) {
                emitCheckedArrayValue(varDecl.getType() == null ? null : type,
                        () -> varDecl.getInitializer().accept(this, context), null, "Initializer", context);
            } else {
                emitDefaultValue(type, context);
            }
            mv.visitFieldInsn(Opcodes.PUTSTATIC, context.getProgramClassName(), varDecl.getName(), desc);
        }

        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        context.setLocalIndexManager(null);
        context.setCurrentMethodVisitor(null);
    }

    /** Сохраняет динамические размеры глобального массива и создаёт массив или проверяет его начальное значение. */
    private void emitGlobalArray(VariableDeclarationNode declaration, Symbol symbol, ArrayType type,
            CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        LocalVariableIndexManager locals = context.getLocalIndexManager();
        locals.enterScope();
        List<Integer> dimensions = captureArrayDimensions(type, null, false, context);
        // Initializers can call a routine that assigns to the global before its value has been stored.
        for (int depth : globalArrayDimensions.get(symbol)) {
            mv.visitVarInsn(Opcodes.ILOAD, dimensions.get(depth));
            mv.visitFieldInsn(Opcodes.PUTSTATIC, context.getProgramClassName(), globalDimensionField(symbol, depth), "I");
        }
        if (declaration.getInitializer() == null) {
            emitNewArray(type, dimensions, context);
        } else {
            declaration.getInitializer().accept(this, context);
            checkArrayDimensions(dimensions, 0, "Initializer", context);
        }
        locals.exitScope();
    }

    /** Создаёт точку входа JVM, которая вызывает исходную подпрограмму main и отбрасывает её результат. */
    private void generateMainEntryPoint(CodegenContext context) {
        String mainDesc = context.getRoutineDescriptor("main");
        if (mainDesc == null) return; // Verified by Pass 1, but safe-check

        ClassWriter cw = context.getCurrentClassWriter();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "main",
                "([Ljava/lang/String;)V",
                null,
                null);
        mv.visitCode();

        // Invoke user's routine main()
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, context.getProgramClassName(), "main", mainDesc, false);

        // If routine main() returns a value (e.g. integer), pop it
        int resultSlots = org.objectweb.asm.Type.getReturnType(mainDesc).getSize();
        if (resultSlots > 0) {
            mv.visitInsn(resultSlots == 2 ? Opcodes.POP2 : Opcodes.POP);
        }

        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }


    /** Генерирует JVM-метод подпрограммы, выделяет слоты параметров и сохраняет ожидаемые размеры массивов. */
    @Override
    public Void visit(RoutineDeclarationNode node, CodegenContext context) {
        if (node.isForwardDeclaration()) {
            return null; // Skip unfulfilled or forward prototype; body compiled in definition
        }

        String descriptor = context.getRoutineDescriptor(node.getName());
        ClassWriter cw = context.getCurrentClassWriter();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                node.getName(),
                descriptor,
                null,
                null);
        mv.visitCode();
        context.setCurrentMethodVisitor(mv);

        // Initialize local slots for this routine
        LocalVariableIndexManager slotManager = new LocalVariableIndexManager();
        context.setLocalIndexManager(slotManager);

        // Allocate slots for parameters
        for (ParameterNode p : node.getParameters()) {
            Symbol sym = context.getSemanticContext().getDeclaredSymbol(p);
            Type type = context.getSymbolType(sym);
            slotManager.allocateSlot(sym, type);
        }

        parameterDimensionSlots.clear();
        for (ParameterNode parameter : node.getParameters()) {
            Symbol symbol = context.getSemanticContext().getDeclaredSymbol(parameter);
            List<Integer> dimensions = captureArrayDimensions(context.getSymbolType(symbol), null, false, context);
            if (!dimensions.isEmpty()) {
                parameterDimensionSlots.put(symbol, dimensions);
                emitVariableLoad(symbol, context);
                checkArrayDimensions(dimensions, 0, "Argument '" + parameter.getName() + "'", context);
                mv.visitInsn(Opcodes.POP);
            }
        }

        // Capture the declared shape once, before the routine body can change its inputs.
        Type result = context.getSymbolType(context.getSemanticContext().getDeclaredSymbol(node));
        returnDimensionSlots = captureArrayDimensions(result, null, false, context);

        // Generate routine body
        if (node.getExpressionBody() != null) {
            node.getExpressionBody().accept(this, context);
            Type retType = context.getExpressionType(node.getExpressionBody());
            emitReturnInsn(retType, context);
        } else if (node.getBody() != null) {
            node.getBody().accept(this, context);
            // Ensure void routines always end with RETURN instruction
            if (descriptor.endsWith("V")) {
                mv.visitInsn(Opcodes.RETURN);
            }
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();

        context.setCurrentMethodVisitor(null);
        context.setLocalIndexManager(null);
        return null;
    }

    /** Выделяет слот локальной переменной и сохраняет в нём начальное значение или значение по умолчанию. */
    @Override
    public Void visit(VariableDeclarationNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (mv == null) return null; // Global variables handled in <clinit>

        Symbol sym = context.getSemanticContext().getDeclaredSymbol(node);
        Type type = context.getSymbolType(sym);
        int slot = context.allocateLocalSlot(sym, type);

        if (node.getInitializer() != null) {
            emitCheckedArrayValue(node.getType() == null ? null : type,
                    () -> node.getInitializer().accept(this, context), null, "Initializer", context);
        } else {
            emitDefaultValue(type, context);
        }

        emitStoreInsn(type, slot, mv);
        return null;
    }

    /** Пропускает объявление типа. Классы записей создаются при генерации программы. */
    @Override
    public Void visit(TypeDeclarationNode node, CodegenContext context) {
        // Record classes are emitted once from their resolved declarations.
        return null;
    }

    /** Пропускает отдельный узел параметра. Слот параметра выделяется при генерации подпрограммы. */
    @Override
    public Void visit(ParameterNode node, CodegenContext context) {
        return null; // Handled during routine parameter binding
    }

    /** Помещает целочисленный литерал в стек операндов. */
    @Override
    public Void visit(IntLiteralNode node, CodegenContext context) {
        emitIntConstant(node.getValue(), context.getCurrentMethodVisitor());
        return null;
    }

    /** Помещает вещественный литерал в стек операндов как значение double. */
    @Override
    public Void visit(RealLiteralNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        double val = node.getValue();
        if (Double.compare(val, 0.0) == 0) {
            mv.visitInsn(Opcodes.DCONST_0);
        } else if (val == 1.0) {
            mv.visitInsn(Opcodes.DCONST_1);
        } else {
            mv.visitLdcInsn(val);
        }
        return null;
    }

    /** Помещает в стек операндов 1 для true и 0 для false. */
    @Override
    public Void visit(BoolLiteralNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        mv.visitInsn(node.getValue() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        return null;
    }

    /** Загружает строковый литерал из пула констант в стек операндов. */
    @Override
    public Void visit(StringLiteralNode node, CodegenContext context) {
        context.getCurrentMethodVisitor().visitLdcInsn(node.getValue());
        return null;
    }

    /** Находит переменную по семантической привязке и загружает её значение. */
    @Override
    public Void visit(VariableReferenceNode node, CodegenContext context) {
        emitVariableLoad(context.getResolvedSymbol(node), context);
        return null;
    }

    /** Загружает в стек значение глобальной переменной, поля текущей записи или локальной переменной. */
    private void emitVariableLoad(Symbol sym, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        Type type = context.getSymbolType(sym);

        if (context.isGlobalVariable(sym)) {
            String fieldName = context.getGlobalFieldName(sym);
            String desc = JVMTypeMapper.toDescriptor(type, context.getProgramClassName());
            mv.visitFieldInsn(Opcodes.GETSTATIC, context.getProgramClassName(), fieldName, desc);
        } else if (constructorFields.containsKey(sym)) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, JVMTypeMapper.toInternalName(constructorFields.get(sym),
                    context.getProgramClassName()), sym.getName(), JVMTypeMapper.toDescriptor(type, context.getProgramClassName()));
        } else {
            int slot = context.getLocalSlot(sym);
            emitLoadInsn(type, slot, mv);
        }
    }

    /** Вычисляет два операнда и генерирует арифметическую, логическую операцию или сравнение. */
    @Override
    public Void visit(BinaryExpressionNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        TokenType op = node.getOperator();
        Type leftType = context.getExpressionType(node.getLeft());
        Type resultType = context.getExpressionType(node);

        // 3.1 Arithmetic Operations (+, -, *, /, %)
        if (op == TokenType.PLUS || op == TokenType.MINUS || op == TokenType.MULT ||
                op == TokenType.DIV || op == TokenType.MOD) {
            node.getLeft().accept(this, context);
            node.getRight().accept(this, context);

            if (resultType == PrimitiveType.INTEGER) {
                switch (op) {
                    case PLUS -> mv.visitInsn(Opcodes.IADD);
                    case MINUS -> mv.visitInsn(Opcodes.ISUB);
                    case MULT -> mv.visitInsn(Opcodes.IMUL);
                    case DIV -> mv.visitInsn(Opcodes.IDIV);
                    case MOD -> mv.visitInsn(Opcodes.IREM);
                    default -> throw new UnsupportedOperationException("Unknown integer op: " + op);
                }
            } else if (resultType == PrimitiveType.REAL) {
                switch (op) {
                    case PLUS -> mv.visitInsn(Opcodes.DADD);
                    case MINUS -> mv.visitInsn(Opcodes.DSUB);
                    case MULT -> mv.visitInsn(Opcodes.DMUL);
                    case DIV -> mv.visitInsn(Opcodes.DDIV);
                    default -> throw new UnsupportedOperationException("Unknown real op: " + op);
                }
            }
            return null;
        }

        // 3.2 Logical Operators (and, or, xor)
        if (op == TokenType.AND || op == TokenType.OR || op == TokenType.XOR) {
            node.getLeft().accept(this, context);
            node.getRight().accept(this, context);
            switch (op) {
                case AND -> mv.visitInsn(Opcodes.IAND);
                case OR -> mv.visitInsn(Opcodes.IOR);
                case XOR -> mv.visitInsn(Opcodes.IXOR);
            }
            return null;
        }

        // 3.3 Relational Comparisons (<, <=, >, >=, =, /=)
        emitComparison(node.getLeft(), node.getRight(), op, leftType, mv, context);
        return null;
    }

    /** Выбирает инструкции сравнения по типу операндов и оставляет в стеке результат 0 или 1. */
    private void emitComparison(Expression left, Expression right, TokenType op, Type operandType,
                                MethodVisitor mv, CodegenContext context) {
        left.accept(this, context);
        right.accept(this, context);

        Label labelTrue = new Label();
        Label labelEnd = new Label();

        if (operandType == PrimitiveType.INTEGER || operandType == PrimitiveType.BOOLEAN) {
            int jumpOpcode = switch (op) {
                case LESS -> Opcodes.IF_ICMPLT;
                case LESS_EQUAL -> Opcodes.IF_ICMPLE;
                case GREATER -> Opcodes.IF_ICMPGT;
                case GREATER_EQUAL -> Opcodes.IF_ICMPGE;
                case EQUAL -> Opcodes.IF_ICMPEQ;
                case NOT_EQUAL -> Opcodes.IF_ICMPNE;
                default -> throw new IllegalArgumentException("Unknown comparison: " + op);
            };
            mv.visitJumpInsn(jumpOpcode, labelTrue);
        } else if (operandType == PrimitiveType.REAL) {
            boolean lessFamily = op == TokenType.LESS || op == TokenType.LESS_EQUAL;
            mv.visitInsn(lessFamily ? Opcodes.DCMPG : Opcodes.DCMPL);
            int jumpOpcode = switch (op) {
                case LESS -> Opcodes.IFLT;
                case LESS_EQUAL -> Opcodes.IFLE;
                case GREATER -> Opcodes.IFGT;
                case GREATER_EQUAL -> Opcodes.IFGE;
                case EQUAL -> Opcodes.IFEQ;
                case NOT_EQUAL -> Opcodes.IFNE;
                default -> throw new IllegalArgumentException("Unknown real comparison: " + op);
            };
            mv.visitJumpInsn(jumpOpcode, labelTrue);
        } else if (operandType == PrimitiveType.STRING) {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false);
            if (op == TokenType.NOT_EQUAL) {
                // Invert result for /=
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.IXOR);
            }
            return;
        } else {
            // Reference equality (=, /=)
            int jumpOpcode = (op == TokenType.EQUAL) ? Opcodes.IF_ACMPEQ : Opcodes.IF_ACMPNE;
            mv.visitJumpInsn(jumpOpcode, labelTrue);
        }

        // False branch: push 0
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitJumpInsn(Opcodes.GOTO, labelEnd);

        // True branch: push 1
        mv.visitLabel(labelTrue);
        mv.visitInsn(Opcodes.ICONST_1);

        mv.visitLabel(labelEnd);
    }

    /** Вычисляет операнд и применяет унарный минус, логическое отрицание или унарный плюс. */
    @Override
    public Void visit(UnaryExpressionNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        node.getOperand().accept(this, context);
        Type operandType = context.getExpressionType(node.getOperand());

        if (node.getOperator() == TokenType.MINUS) {
            if (operandType == PrimitiveType.INTEGER) {
                mv.visitInsn(Opcodes.INEG);
            } else if (operandType == PrimitiveType.REAL) {
                mv.visitInsn(Opcodes.DNEG);
            }
        } else if (node.getOperator() == TokenType.NOT) {
            // Invert boolean 0 <-> 1
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IXOR);
        }
        // Unary PLUS is a no-op
        return null;
    }

    /** Генерирует преобразование типов и проверяет, что при приведении целого к boolean значение равно 0 или 1. */
    @Override
    public Void visit(CastExpressionNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        node.getExpression().accept(this, context);

        Type fromType = context.getExpressionType(node.getExpression());
        Type targetType = context.getExpressionType(node);

        if ((fromType == PrimitiveType.INTEGER || fromType == PrimitiveType.BOOLEAN)
                && targetType == PrimitiveType.REAL) {
            mv.visitInsn(Opcodes.I2D);
        } else if (fromType == PrimitiveType.REAL && targetType == PrimitiveType.INTEGER) {
            // Vitebsk specification: copying with rounding to nearest integer
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "round", "(D)J", false);
            mv.visitInsn(Opcodes.L2I);
        } else if (fromType == PrimitiveType.BOOLEAN && targetType == PrimitiveType.INTEGER) {
            // No-op: in JVM boolean is represented as int (0 or 1)
        } else if (fromType == PrimitiveType.INTEGER && targetType == PrimitiveType.BOOLEAN) {
            Label valid = new Label();
            mv.visitInsn(Opcodes.DUP);
            mv.visitJumpInsn(Opcodes.IFEQ, valid);
            mv.visitInsn(Opcodes.DUP);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, valid);
            mv.visitInsn(Opcodes.POP);
            mv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalArgumentException");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn("integer as boolean requires 0 or 1");
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>",
                    "(Ljava/lang/String;)V", false);
            mv.visitInsn(Opcodes.ATHROW);
            mv.visitLabel(valid);
        }
        return null;
    }

    /** Вычисляет аргументы слева направо и вызывает подпрограмму, оставляя её результат в стеке. */
    @Override
    public Void visit(RoutineCallExpressionNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();

        // 1. Evaluate arguments onto stack left-to-right
        for (Expression arg : node.getArguments()) {
            arg.accept(this, context);
        }

        // 2. Invoke static routine method
        String descriptor = context.getRoutineDescriptor(node.getRoutineName());
        if (descriptor == null) {
            throw new IllegalStateException("Undefined routine descriptor for: " + node.getRoutineName());
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                context.getProgramClassName(),
                node.getRoutineName(),
                descriptor,
                false);
        return null;
    }

    /** Генерирует элементы блока по порядку и освобождает его локальные слоты после завершения. */
    @Override
    public Void visit(BodyNode node, CodegenContext context) {
        LocalVariableIndexManager slots = context.getLocalIndexManager();
        if (slots != null) {
            slots.enterScope();
        }
        for (ru.innopolis.ast.ASTNode item : node.getItems()) {
            item.accept(this, context);
        }
        if (slots != null) {
            slots.exitScope();
        }
        return null;
    }

    /** Генерирует выход из подпрограммы с вычисленным значением или без него. */
    @Override
    public Void visit(ReturnStatementNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (node.getValue() != null) {
            node.getValue().accept(this, context);
            Type retType = context.getExpressionType(node.getValue());
            emitReturnInsn(retType, context);
        } else {
            mv.visitInsn(Opcodes.RETURN);
        }
        return null;
    }

    /** Генерирует вызов как инструкцию и удаляет возвращённое значение из стека, если оно есть. */
    @Override
    public Void visit(RoutineCallStatementNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        node.getCall().accept(this, context);

        // If function returns a value, discard it from the stack
        Type retType = context.getExpressionType(node.getCall());
        if (retType != null && !(retType instanceof VoidType)) {
            if (retType == PrimitiveType.REAL) {
                mv.visitInsn(Opcodes.POP2);
            } else {
                mv.visitInsn(Opcodes.POP);
            }
        }
        return null;
    }

    /** Записывает значение в переменную, поле или элемент массива, проверяя размеры при присваивании массива. */
    @Override
    public Void visit(AssignmentNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();

        // Basic variable assignment
        if (node.getTarget() instanceof VariableReferenceNode varRef) {
            Symbol sym = context.getResolvedSymbol(varRef);
            Type type = context.getSymbolType(sym);
            emitCheckedArrayValue(type, () -> node.getValue().accept(this, context),
                    depth -> emitVariableDimension(sym, depth, context), "Assignment", context);

            if (context.isGlobalVariable(sym)) {
                String fieldName = context.getGlobalFieldName(sym);
                String desc = JVMTypeMapper.toDescriptor(type, context.getProgramClassName());
                mv.visitFieldInsn(Opcodes.PUTSTATIC, context.getProgramClassName(), fieldName, desc);
            } else {
                int slot = context.getLocalSlot(sym);
                emitStoreInsn(type, slot, mv);
            }
            return null;
        }

        if (node.getTarget() instanceof ArrayAccessNode element) {
            element.getArray().accept(this, context);
            element.getIndex().accept(this, context);
            Type type = context.getExpressionType(element);
            emitCheckedArrayValue(type, () -> node.getValue().accept(this, context),
                    depth -> emitPreviousDimension(depth, () -> {
                        mv.visitInsn(Opcodes.DUP2);
                        mv.visitInsn(Opcodes.AALOAD);
                    }, context), true, "Assignment", context);
            mv.visitInsn(arrayOpcode(type, Opcodes.IASTORE, context));
        } else if (node.getTarget() instanceof RecordAccessNode field) {
            field.getRecord().accept(this, context);
            emitCheckedArrayValue(context.getExpressionType(field), () -> node.getValue().accept(this, context),
                    depth -> emitPreviousDimension(depth, () -> {
                        mv.visitInsn(Opcodes.DUP);
                        emitFieldAccess(field, Opcodes.GETFIELD, context);
                    }, context), "Assignment", context);
            emitFieldAccess(field, Opcodes.PUTFIELD, context);
        } else {
            throw new IllegalArgumentException("Invalid assignment target: " + node.getTarget());
        }
        return null;
    }

    /** Генерирует условный переход между ветвями if и else. */
    @Override
    public Void visit(IfStatementNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        BodyNode elseBody = node.getElseBody();
        Label labelEnd = new Label();
        Label labelFalse = elseBody == null ? labelEnd : new Label();

        node.getCondition().accept(this, context);
        mv.visitJumpInsn(Opcodes.IFEQ, labelFalse);
        node.getThenBody().accept(this, context);
        if (elseBody != null) {
            mv.visitJumpInsn(Opcodes.GOTO, labelEnd);
            mv.visitLabel(labelFalse);
            elseBody.accept(this, context);
        }

        mv.visitLabel(labelEnd);
        return null;
    }

    /** Генерирует цикл while с проверкой условия перед каждой итерацией. */
    @Override
    public Void visit(WhileLoopNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        Label labelStart = new Label();
        Label labelEnd = new Label();

        mv.visitLabel(labelStart);
        node.getCondition().accept(this, context);
        mv.visitJumpInsn(Opcodes.IFEQ, labelEnd);

        node.getBody().accept(this, context);
        mv.visitJumpInsn(Opcodes.GOTO, labelStart);

        mv.visitLabel(labelEnd);
        return null;
    }

    /** Генерирует цикл for по включительному диапазону или по массиву, учитывая обратный порядок. */
    @Override
    public Void visit(ForLoopNode node, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        LocalVariableIndexManager locals = context.getLocalIndexManager();
        locals.enterScope();
        RangeNode range = node.getRange();
        Symbol loopVariable = context.getSemanticContext().getDeclaredSymbol(node);
        Type elementType = context.getSymbolType(loopVariable);
        int variableSlot = context.allocateLocalSlot(loopVariable, elementType);
        boolean arrayIteration = range.isArrayIteration();
        int counterSlot = arrayIteration ? locals.allocateTemporarySlot(PrimitiveType.INTEGER) : variableSlot;
        int limitSlot = locals.allocateTemporarySlot(PrimitiveType.INTEGER);
        boolean reverse = node.isReverse();
        int lowerSlot = reverse ? limitSlot : counterSlot;
        int upperSlot = reverse ? counterSlot : limitSlot;

        range.accept(this, context);
        int arraySlot = -1;
        if (arrayIteration) {
            arraySlot = locals.allocateTemporarySlot(context.getExpressionType(range.getStart()));
            mv.visitVarInsn(Opcodes.ASTORE, arraySlot);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, lowerSlot);
            mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
            mv.visitInsn(Opcodes.ARRAYLENGTH);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
        }
        mv.visitVarInsn(Opcodes.ISTORE, upperSlot);
        if (!arrayIteration) {
            mv.visitVarInsn(Opcodes.ISTORE, lowerSlot);
        }

        Label body = new Label();
        Label end = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, lowerSlot);
        mv.visitVarInsn(Opcodes.ILOAD, upperSlot);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, end);

        mv.visitLabel(body);
        if (arrayIteration) {
            mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
            mv.visitVarInsn(Opcodes.ILOAD, counterSlot);
            mv.visitInsn(arrayOpcode(elementType, Opcodes.IALOAD, context));
            emitStoreInsn(elementType, variableSlot, mv);
        }
        node.getBody().accept(this, context);

        // Stop before stepping past the last value, including Integer.MIN_VALUE and MAX_VALUE.
        mv.visitVarInsn(Opcodes.ILOAD, counterSlot);
        mv.visitVarInsn(Opcodes.ILOAD, limitSlot);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, end);
        mv.visitIincInsn(counterSlot, reverse ? -1 : 1);
        mv.visitJumpInsn(Opcodes.GOTO, body);
        mv.visitLabel(end);
        locals.exitScope();
        return null;
    }

    /** Загружает массив для перебора или вычисляет обе границы числового диапазона. */
    @Override
    public Void visit(RangeNode node, CodegenContext context) {
        node.getStart().accept(this, context);
        if (!node.isArrayIteration()) {
            node.getEnd().accept(this, context);
        }
        return null;
    }

    /** Печатает значения выражений по порядку и добавляет один перевод строки. */
    @Override
    public Void visit(PrintStatementNode node, CodegenContext context) {
        // Print the arguments in order and terminate the statement with one newline.
        MethodVisitor mv = context.getCurrentMethodVisitor();
        for (Expression expr : node.getExpressions()) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
            expr.accept(this, context);
            Type type = context.getExpressionType(expr);
            String desc = "(" + JVMTypeMapper.toDescriptor(type, context.getProgramClassName()) + ")V";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "print", desc, false);
        }
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println", "()V", false);
        return null;
    }

    /** Вычисляет ссылку на массив и индекс, затем загружает элемент в стек. */
    @Override
    public Void visit(ArrayAccessNode node, CodegenContext context) {
        node.getArray().accept(this, context);
        node.getIndex().accept(this, context);
        context.getCurrentMethodVisitor().visitInsn(arrayOpcode(context.getExpressionType(node), Opcodes.IALOAD, context));
        return null;
    }

    /** Загружает поле записи или длину массива при обращении к свойству size. */
    @Override
    public Void visit(RecordAccessNode node, CodegenContext context) {
        node.getRecord().accept(this, context);
        if (context.getExpressionType(node.getRecord()) instanceof ArrayType) {
            context.getCurrentMethodVisitor().visitInsn(Opcodes.ARRAYLENGTH);
        } else {
            emitFieldAccess(node, Opcodes.GETFIELD, context);
        }
        return null;
    }

    /** Подбирает инструкцию чтения или записи элемента массива по его JVM-типу. */
    private int arrayOpcode(Type element, int integerOpcode, CodegenContext context) {
        String descriptor = JVMTypeMapper.toDescriptor(element, context.getProgramClassName());
        return org.objectweb.asm.Type.getType(descriptor).getOpcode(integerOpcode);
    }

    /** Генерирует чтение или запись поля с JVM-именем класса и дескриптором поля. */
    private void emitFieldAccess(RecordAccessNode field, int opcode, CodegenContext context) {
        String owner = JVMTypeMapper.toInternalName(context.getExpressionType(field.getRecord()), context.getProgramClassName());
        String descriptor = JVMTypeMapper.toDescriptor(context.getExpressionType(field), context.getProgramClassName());
        context.getCurrentMethodVisitor().visitFieldInsn(opcode, owner, field.getFieldName(), descriptor);
    }

    /** Пропускает узел примитивного типа, который сам по себе не требует байткода. */
    @Override
    public Void visit(PrimitiveTypeNode node, CodegenContext context) {
        return null;
    }

    /** Пропускает узел типа массива. Выделение массива выполняется там, где он создаётся. */
    @Override
    public Void visit(ArrayTypeNode node, CodegenContext context) {
        return null;
    }

    /** Пропускает узел типа записи. Её класс генерируется при обработке программы. */
    @Override
    public Void visit(RecordTypeNode node, CodegenContext context) {
        return null;
    }

    /** Пропускает ссылку на именованный тип. Генератор использует тип, разрешённый семантическим анализом. */
    @Override
    public Void visit(NamedTypeNode node, CodegenContext context) {
        return null;
    }


    /** Выбирает компактную JVM-инструкцию для загрузки целочисленной константы. */
    private void emitIntConstant(int val, MethodVisitor mv) {
        if (val >= -1 && val <= 5) {
            mv.visitInsn(switch (val) {
                case -1 -> Opcodes.ICONST_M1;
                case 0 -> Opcodes.ICONST_0;
                case 1 -> Opcodes.ICONST_1;
                case 2 -> Opcodes.ICONST_2;
                case 3 -> Opcodes.ICONST_3;
                case 4 -> Opcodes.ICONST_4;
                case 5 -> Opcodes.ICONST_5;
                default -> throw new IllegalStateException();
            });
        } else if (val >= Byte.MIN_VALUE && val <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, val);
        } else if (val >= Short.MIN_VALUE && val <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, val);
        } else {
            mv.visitLdcInsn(val);
        }
    }

    /** Помещает в стек значение по умолчанию для указанного типа, при необходимости создавая объект или массив. */
    private void emitDefaultValue(Type type, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (type == PrimitiveType.INTEGER || type == PrimitiveType.BOOLEAN) {
            mv.visitInsn(Opcodes.ICONST_0);
        } else if (type == PrimitiveType.REAL) {
            mv.visitInsn(Opcodes.DCONST_0);
        } else if (type == PrimitiveType.STRING) {
            mv.visitLdcInsn("");
        } else if (type instanceof RecordType record) {
            String owner = JVMTypeMapper.toInternalName(type, context.getProgramClassName());
            mv.visitTypeInsn(Opcodes.NEW, owner);
            mv.visitInsn(Opcodes.DUP);
            List<Symbol> parameters = recordParameters(record, context);
            for (Symbol parameter : parameters) emitVariableLoad(parameter, context);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "<init>", constructorDescriptor(parameters, context), false);
        } else if (type instanceof ArrayType array && array.isSized()) {
            emitNewArray(array, context);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }
    }

    /** Создаёт массив, вычисляя размеры из объявления типа. */
    private void emitNewArray(ArrayType array, CodegenContext context) {
        emitNewArray(array, List.of(), context);
    }

    /** Выделяет массив по вычисленным или сохранённым размерам и заполняет строковые элементы и записи. */
    private void emitNewArray(ArrayType array, List<Integer> dimensionSlots, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        int dimensions = 0;
        Type element = array;
        while (element instanceof ArrayType dimension && dimension.isSized()) {
            if (dimensionSlots.isEmpty()) emitDimension(dimension, context);
            else mv.visitVarInsn(Opcodes.ILOAD, dimensionSlots.get(dimensions));
            dimensions++;
            element = dimension.getElementType();
        }
        if (dimensions > 1) {
            mv.visitMultiANewArrayInsn(JVMTypeMapper.toDescriptor(array, context.getProgramClassName()), dimensions);
        } else if (element == PrimitiveType.INTEGER) {
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        } else if (element == PrimitiveType.REAL) {
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_DOUBLE);
        } else if (element == PrimitiveType.BOOLEAN) {
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_BOOLEAN);
        } else {
            mv.visitTypeInsn(Opcodes.ANEWARRAY, JVMTypeMapper.toInternalName(element, context.getProgramClassName()));
        }
        if (element == PrimitiveType.STRING || element instanceof RecordType) {
            fillReferenceArray(dimensions, element, context);
        }
    }

    /** Загружает размер измерения, проверяя положительность размера, вычисляемого во время выполнения. */
    private void emitDimension(ArrayType dimension, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (dimension.getSize() != null) {
            emitIntConstant(dimension.getSize(), mv);
            return;
        }
        context.getSemanticContext().getOptimizedExpression(dimension.getSizeExpression()).accept(this, context);
        Label positive = new Label();
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFGT, positive);
        emitArrayError("Array size must be positive", mv);
        mv.visitLabel(positive);
    }

    /** Генерирует байткод, который выбрасывает IllegalArgumentException с сообщением о массиве. */
    private void emitArrayError(String message, MethodVisitor mv) {
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalArgumentException");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(message);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitInsn(Opcodes.ATHROW);
    }

    /** Заполняет все внутренние массивы пустыми строками или отдельными экземплярами записей. */
    private void fillReferenceArray(int dimensions, Type element, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (dimensions > 1) {
            forEachRow(context, () -> fillReferenceArray(dimensions - 1, element, context));
        } else if (element == PrimitiveType.STRING) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn("");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill",
                    "([Ljava/lang/Object;Ljava/lang/Object;)V", false);
        } else {
            forEachArrayIndex(context, index -> {
                mv.visitInsn(Opcodes.DUP);
                mv.visitVarInsn(Opcodes.ILOAD, index);
                emitDefaultValue(element, context);
                mv.visitInsn(Opcodes.AASTORE);
            }, -1);
        }
    }

    /** Вычисляет значение и проверяет заданные размеры массива без сверки с прежней длиной открытых измерений. */
    private void emitCheckedArrayValue(Type type, Runnable emitValue, IntConsumer emitExpectedDimension,
            String operation, CodegenContext context) {
        emitCheckedArrayValue(type, emitValue, emitExpectedDimension, false, operation, context);
    }

    /** Вычисляет значение, сверяет размеры массива и при необходимости проверяет длину заменяемого подмассива. */
    private void emitCheckedArrayValue(Type type, Runnable emitValue, IntConsumer emitExpectedDimension,
            boolean preserveRowShape, String operation, CodegenContext context) {
        if (!(type instanceof ArrayType)) {
            emitValue.run();
            return;
        }

        LocalVariableIndexManager locals = context.getLocalIndexManager();
        locals.enterScope();
        List<Integer> dimensions = captureArrayDimensions(type, emitExpectedDimension, preserveRowShape, context);
        emitValue.run();
        if (!dimensions.isEmpty()) checkArrayDimensions(dimensions, 0, operation, context);
        locals.exitScope();
    }

    /** Сохраняет ожидаемые размеры массива во временных слотах и возвращает их по порядку измерений. */
    private List<Integer> captureArrayDimensions(Type type, IntConsumer emitExpectedDimension, boolean preserveRowShape,
            CodegenContext context) {
        List<Integer> dimensions = new ArrayList<>();
        MethodVisitor mv = context.getCurrentMethodVisitor();
        for (Type component = type; component instanceof ArrayType array; component = array.getElementType()) {
            int slot = -1;
            // An open parameter can alias a fixed matrix. Replacing a row must preserve its actual shape.
            if (array.isSized() || preserveRowShape) {
                if (emitExpectedDimension == null || array.getSize() != null) {
                    emitDimension(array, context);
                } else {
                    emitExpectedDimension.accept(dimensions.size());
                }
                slot = context.getLocalIndexManager().allocateTemporarySlot(PrimitiveType.INTEGER);
                mv.visitVarInsn(Opcodes.ISTORE, slot);
            }
            dimensions.add(slot);
        }
        while (!dimensions.isEmpty() && dimensions.getLast() < 0) dimensions.removeLast();
        return dimensions;
    }

    /** Загружает сохранённый размер параметра или глобальной переменной либо читает размер прежнего значения. */
    private void emitVariableDimension(Symbol symbol, int depth, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        List<Integer> parameterSlots = parameterDimensionSlots.get(symbol);
        if (parameterSlots != null) {
            mv.visitVarInsn(Opcodes.ILOAD, parameterSlots.get(depth));
        } else if (globalArrayDimensions.containsKey(symbol)) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, context.getProgramClassName(), globalDimensionField(symbol, depth), "I");
        } else {
            emitPreviousDimension(depth, () -> emitVariableLoad(symbol, context), context);
        }
    }

    /** Помещает в стек найденный размер прежнего массива или 0, если подходящего подмассива нет. */
    private void emitPreviousDimension(int depth, Runnable loadPrevious, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        LocalVariableIndexManager locals = context.getLocalIndexManager();
        locals.enterScope();
        int length = locals.allocateTemporarySlot(PrimitiveType.INTEGER);
        // Zero means there was no reachable row from which to recover this positive size.
        emitIntConstant(0, mv);
        mv.visitVarInsn(Opcodes.ISTORE, length);
        loadPrevious.run();
        findPreviousDimension(depth, length, context);
        mv.visitInsn(Opcodes.POP);
        mv.visitVarInsn(Opcodes.ILOAD, length);
        locals.exitScope();
    }

    /** Ищет размер на нужной глубине, пропуская отсутствующие подмассивы. */
    private void findPreviousDimension(int depth, int length, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        Label absent = new Label();
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFNULL, absent);
        if (depth == 0) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitInsn(Opcodes.ARRAYLENGTH);
            mv.visitVarInsn(Opcodes.ISTORE, length);
        } else {
            forEachRow(context, () -> findPreviousDimension(depth - 1, length, context), length);
        }
        mv.visitLabel(absent);
    }

    /** Сверяет длину массива с ожидаемым размером и рекурсивно проверяет вложенные измерения. */
    private void checkArrayDimensions(List<Integer> dimensions, int depth, String operation, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        int slot = dimensions.get(depth);
        if (slot >= 0) {
            Label matches = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, slot);
            mv.visitJumpInsn(Opcodes.IFEQ, matches);
            mv.visitInsn(Opcodes.DUP);
            mv.visitInsn(Opcodes.ARRAYLENGTH);
            mv.visitVarInsn(Opcodes.ILOAD, slot);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, matches);
            emitArrayError(operation + " array size mismatch at dimension " + (depth + 1), mv);
            mv.visitLabel(matches);
        }
        if (depth + 1 < dimensions.size()) {
            forEachRow(context, () -> checkArrayDimensions(dimensions, depth + 1, operation, context));
        }
    }

    // Visit each row on the operand stack, preserving the original array reference.
    /** Генерирует обход всех подмассивов без досрочного выхода. */
    private void forEachRow(CodegenContext context, Runnable emitRowBody) {
        forEachRow(context, emitRowBody, -1);
    }

    /** Генерирует обход подмассивов и может завершить его после нахождения положительной длины. */
    private void forEachRow(CodegenContext context, Runnable emitRowBody, int foundLengthSlot) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        forEachArrayIndex(context, index -> {
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ILOAD, index);
            mv.visitInsn(Opcodes.AALOAD);
            emitRowBody.run();
            mv.visitInsn(Opcodes.POP);
        }, foundLengthSlot);
    }

    /** Генерирует цикл по индексам массива с возможностью досрочного выхода. */
    private void forEachArrayIndex(CodegenContext context, IntConsumer emitBody, int foundLengthSlot) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        LocalVariableIndexManager locals = context.getLocalIndexManager();
        locals.enterScope();
        int index = locals.allocateTemporarySlot(PrimitiveType.INTEGER);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, index);
        Label loop = new Label();
        Label end = new Label();
        mv.visitLabel(loop);
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ARRAYLENGTH);
        mv.visitVarInsn(Opcodes.ILOAD, index);
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, end);
        emitBody.accept(index);
        if (foundLengthSlot >= 0) {
            mv.visitVarInsn(Opcodes.ILOAD, foundLengthSlot);
            mv.visitJumpInsn(Opcodes.IFGT, end);
        }
        mv.visitIincInsn(index, 1);
        mv.visitJumpInsn(Opcodes.GOTO, loop);
        mv.visitLabel(end);
        locals.exitScope();
    }

    /** Загружает значение из локального слота инструкцией, подходящей его типу. */
    private void emitLoadInsn(Type type, int slot, MethodVisitor mv) {
        if (type == PrimitiveType.INTEGER || type == PrimitiveType.BOOLEAN) {
            mv.visitVarInsn(Opcodes.ILOAD, slot);
        } else if (type == PrimitiveType.REAL) {
            mv.visitVarInsn(Opcodes.DLOAD, slot);
        } else {
            mv.visitVarInsn(Opcodes.ALOAD, slot);
        }
    }

    /** Сохраняет значение из стека в локальный слот инструкцией, подходящей его типу. */
    private void emitStoreInsn(Type type, int slot, MethodVisitor mv) {
        if (type == PrimitiveType.INTEGER || type == PrimitiveType.BOOLEAN) {
            mv.visitVarInsn(Opcodes.ISTORE, slot);
        } else if (type == PrimitiveType.REAL) {
            mv.visitVarInsn(Opcodes.DSTORE, slot);
        } else {
            mv.visitVarInsn(Opcodes.ASTORE, slot);
        }
    }

    /** Генерирует инструкцию возврата по типу значения и проверяет размеры возвращаемого массива. */
    private void emitReturnInsn(Type type, CodegenContext context) {
        MethodVisitor mv = context.getCurrentMethodVisitor();
        if (type == null || type instanceof VoidType) {
            mv.visitInsn(Opcodes.RETURN);
        } else if (type == PrimitiveType.INTEGER || type == PrimitiveType.BOOLEAN) {
            mv.visitInsn(Opcodes.IRETURN);
        } else if (type == PrimitiveType.REAL) {
            mv.visitInsn(Opcodes.DRETURN);
        } else {
            if (!returnDimensionSlots.isEmpty()) checkArrayDimensions(returnDimensionSlots, 0, "Return", context);
            mv.visitInsn(Opcodes.ARETURN);
        }
    }
}
