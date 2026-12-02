package ru.innopolis.lexer;

public class LexicalException extends RuntimeException {
    public LexicalException(String message, int line, int column) {
        super(message + " at line " + line + ":" + column);
    }
}
