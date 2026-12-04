package ru.innopolis.codegen;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.util.TraceClassVisitor;

import java.io.PrintWriter;
import java.io.StringWriter;


public final class BytecodePrinter {

    private BytecodePrinter() {}

    public static String disassemble(byte[] bytecode) {
        if (bytecode == null || bytecode.length == 0) {
            return "<empty bytecode>";
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        ClassReader cr = new ClassReader(bytecode);
        TraceClassVisitor tcv = new TraceClassVisitor(pw);
        cr.accept(tcv, 0);
        return sw.toString().trim();
    }
}
