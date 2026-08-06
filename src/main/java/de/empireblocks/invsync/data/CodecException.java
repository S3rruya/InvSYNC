package de.empireblocks.invsync.data;

/** Thrown when stored data cannot be read back. Never swallowed: a decode failure must not silently drop items. */
public class CodecException extends Exception {

    public CodecException(String message) {
        super(message);
    }

    public CodecException(String message, Throwable cause) {
        super(message, cause);
    }
}
