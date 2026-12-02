package ru.innopolis.semantic.type;

import ru.innopolis.ast.TypeNode;
import ru.innopolis.ast.declaration.VariableDeclarationNode;
import ru.innopolis.ast.expression.Expression;
import ru.innopolis.ast.type.ArrayTypeNode;
import ru.innopolis.ast.type.NamedTypeNode;
import ru.innopolis.ast.type.PrimitiveTypeNode;
import ru.innopolis.ast.type.RecordTypeNode;
import ru.innopolis.semantic.context.SemanticContext;
import ru.innopolis.semantic.scope.IScope;
import ru.innopolis.semantic.symbol.TypeSymbol;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

public class TypeResolver {
    private final SemanticContext context;
    private final BiFunction<Expression, IScope, Type> expressionTyper;

    private final Map<TypeSymbol, Type> namedTypes = new HashMap<>();
    private final Map<TypeNode, Type> nodeTypes = new HashMap<>();
    private final Set<TypeSymbol> inProgress = new HashSet<>();
    private final Map<String, Integer> recordCounts = new HashMap<>();

    public TypeResolver(SemanticContext context, BiFunction<Expression, IScope, Type> expressionTyper) {
        this.context = context;
        this.expressionTyper = expressionTyper;
    }

    public Type resolve(TypeNode node, IScope scope) {
        if (node == null) return VoidType.INSTANCE;
        if (node instanceof PrimitiveTypeNode p) return resolvePrimitive(p);
        if (node instanceof NamedTypeNode n) return resolveNamed(n, scope);

        Type cached = nodeTypes.get(node);
        if (cached != null) return cached;
        Type result;
        if (node instanceof ArrayTypeNode a) {
            result = resolveArray(a, scope);
        } else if (node instanceof RecordTypeNode r) {
            result = resolveRecord(r, "record", scope);
        } else {
            result = ErrorType.INSTANCE;
        }
        nodeTypes.put(node, result);
        return result;
    }

    public Type resolveVariableType(VariableDeclarationNode node, IScope scope) {
        Type declared = resolve(node.getType(), scope);
        int dimension = 1;
        for (Type component = declared; component instanceof ArrayType array; component = array.getElementType()) {
            if (!array.isSized()) {
                String size = dimension == 1 ? "an array size" : "an array size for dimension " + dimension;
                context.addError(node.getPosition(), "Variable '" + node.getName() + "' needs " + size
                        + ": sizeless 'array T' is allowed only for parameters and return types");
                return ErrorType.INSTANCE;
            }
            dimension++;
        }
        return declared;
    }

    public Type resolveSymbol(TypeSymbol symbol, IScope scope) {
        Type cached = namedTypes.get(symbol);
        if (cached != null) return cached;
        if (inProgress.contains(symbol)) {
            context.addError(symbol.getPosition(), "Recursive type definition '" + symbol.getName() + "' is not supported");
            return ErrorType.INSTANCE;
        }

        inProgress.add(symbol);
        IScope declaringScope = declaringScope(symbol, scope);
        Type result;
        if (symbol.getDeclaredType() instanceof RecordTypeNode r) {
            result = nodeTypes.get(r);
            if (result == null) {
                result = resolveRecord(r, symbol.getName(), declaringScope);
                nodeTypes.put(r, result);
            }
        } else {
            result = resolve(symbol.getDeclaredType(), declaringScope);
        }
        inProgress.remove(symbol);

        namedTypes.put(symbol, result);
        return result;
    }

    private Type resolvePrimitive(PrimitiveTypeNode node) {
        return switch (node.getKind()) {
            case INTEGER -> PrimitiveType.INTEGER;
            case REAL -> PrimitiveType.REAL;
            case BOOLEAN -> PrimitiveType.BOOLEAN;
            case STRING -> PrimitiveType.STRING;
            default -> ErrorType.INSTANCE;
        };
    }

    private Type resolveNamed(NamedTypeNode node, IScope scope) {
        TypeSymbol symbol = context.getResolvedType(node);
        return symbol == null ? ErrorType.INSTANCE : resolveSymbol(symbol, scope);
    }

    private Type resolveArray(ArrayTypeNode node, IScope scope) {
        Type element = resolve(node.getElementType(), scope);
        if (node.getSize() == null) {
            return new ArrayType(element, null, false);
        }

        Type sizeType = expressionTyper.apply(node.getSize(), scope);
        if (!sizeType.isError() && sizeType != PrimitiveType.INTEGER) {
            context.addError(node.getSize().getPosition(), "Array size must be integer, got " + sizeType);
            return new ArrayType(element, null, true);
        }
        Integer size = ConstantEvaluator.evaluateInt(node.getSize());
        if (size != null && size <= 0) {
            context.addError(node.getSize().getPosition(), "Array size must be positive, got " + size);
            size = null;
        }
        return new ArrayType(element, size, true, node.getSize());
    }

    private Type resolveRecord(RecordTypeNode node, String name, IScope scope) {
        int occurrence = recordCounts.merge(name, 1, Integer::sum);
        RecordType record = new RecordType(name, occurrence == 1 ? name : name + "$" + occurrence);
        context.registerRecord(record, node);
        IScope fieldScope = context.getNodeScope(node) != null ? context.getNodeScope(node) : scope;
        for (VariableDeclarationNode field : node.getFields()) {
            Type fieldType;
            Type initializer = field.getInitializer() == null ? null : expressionTyper.apply(field.getInitializer(), fieldScope);
            if (field.getType() != null) {
                fieldType = resolveVariableType(field, fieldScope);
                if (initializer != null && !TypeSystem.isAssignable(fieldType, initializer)) {
                    context.addError(field.getPosition(), "Cannot initialize field '" + field.getName()
                            + "' of type " + fieldType + " with " + initializer);
                }
            } else if (initializer != null) {
                fieldType = initializer;
            } else {
                fieldType = ErrorType.INSTANCE;
            }
            record.addField(field.getName(), fieldType);
            context.putSymbolType(context.getDeclaredSymbol(field), fieldType);
        }
        return record;
    }

    private static IScope declaringScope(TypeSymbol symbol, IScope scope) {
        IScope current = scope;
        while (current != null) {
            if (current.findInScope(symbol.getName()) == symbol) return current;
            current = current.getEnclosingScope();
        }
        return scope;
    }
}
