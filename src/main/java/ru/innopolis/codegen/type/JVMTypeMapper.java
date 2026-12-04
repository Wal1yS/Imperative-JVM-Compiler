package ru.innopolis.codegen.type;

import ru.innopolis.semantic.type.*;

import java.util.List;

public final class JVMTypeMapper {

    private JVMTypeMapper() {}

    public static String toDescriptor(Type type, String programClassName) {
        if (type == null || type instanceof VoidType) {
            return "V";
        }
        if (type == PrimitiveType.INTEGER) {
            return "I";
        }
        if (type == PrimitiveType.REAL) {
            return "D";
        }
        if (type == PrimitiveType.BOOLEAN) {
            return "Z";
        }
        if (type == PrimitiveType.STRING) {
            return "Ljava/lang/String;";
        }
        if (type instanceof ArrayType arrayType) {
            return "[" + toDescriptor(arrayType.getElementType(), programClassName);
        }
        if (type instanceof RecordType recordType) {
            return "L" + toRecordInternalName(recordType.getDeclarationName(), programClassName) + ";";
        }
        return "Ljava/lang/Object;";
    }

    public static String toInternalName(Type type, String programClassName) {
        if (type == PrimitiveType.STRING) {
            return "java/lang/String";
        }
        if (type instanceof ArrayType arrayType) {
            return toDescriptor(arrayType, programClassName);
        }
        if (type instanceof RecordType recordType) {
            return toRecordInternalName(recordType.getDeclarationName(), programClassName);
        }
        return "java/lang/Object";
    }

    public static String toRecordInternalName(String recordName, String programClassName) {
        return programClassName + "$Record_" + recordName;
    }

    public static String toMethodDescriptor(List<Type> parameterTypes, Type returnType, String programClassName) {
        StringBuilder sb = new StringBuilder("(");
        if (parameterTypes != null) {
            for (Type paramType : parameterTypes) {
                sb.append(toDescriptor(paramType, programClassName));
            }
        }
        sb.append(")");
        sb.append(toDescriptor(returnType, programClassName));
        return sb.toString();
    }
}
