package dev.jvmmcp.core.model;

/** Individual frame in a thread execution stack trace. */
public record ThreadStackFrame(
        String className,
        String methodName,
        String fileName,
        int lineNumber,
        boolean isNativeMethod) {
    public static ThreadStackFrame from(StackTraceElement element) {
        if (element == null) {
            return new ThreadStackFrame("Unknown", "unknown", null, -1, false);
        }
        return new ThreadStackFrame(
                element.getClassName(),
                element.getMethodName(),
                element.getFileName(),
                element.getLineNumber(),
                element.isNativeMethod());
    }

    /**
     * Parses a stack frame string (such as those emitted by HotSpot JSON thread dumps).
     *
     * @param text string representation of a stack trace line, e.g. {@code
     *     "java.base/java.lang.Thread.getStackTrace(Thread.java:2451)"}
     * @return parsed {@link ThreadStackFrame}
     */
    public static ThreadStackFrame parse(String text) {
        if (text == null || text.isBlank()) {
            return new ThreadStackFrame("Unknown", "unknown", null, -1, false);
        }
        String s = text.trim(); // s = "com.example.OrderService$$Lambda/0x0000000801001234.run(Unknown Source)";
        int openParen = s.indexOf('('); //openParen = 59
        
        int closeParen = s.lastIndexOf(')'); 
        if (openParen < 0 || closeParen <= openParen) {
            return new ThreadStackFrame("Unknown", s, null, -1, false);
        }
        //from
       String classAndMethod = s.substring(0, openParen); // com.example.OrderService$$Lambda/0x0000000801001234.run

        // Preserve the hidden-class suffix used by JDK 21+.
        String hiddenClassSuffix = "";
        int hiddenClassSlash = classAndMethod.lastIndexOf("/0x");//hiddenClassSlash = 41.
        if (hiddenClassSlash >= 0) {
            hiddenClassSuffix = classAndMethod.substring(hiddenClassSlash);//hiddenClassSuffix = "/0x0000000801001234.run"
            classAndMethod = classAndMethod.substring(0, hiddenClassSlash);//com.example.OrderService$$Lambda
        }

        // Remove classloader and module prefixes.
        int prefixSlash = classAndMethod.lastIndexOf('/');
        if (prefixSlash >= 0) {
            classAndMethod = classAndMethod.substring(prefixSlash + 1);
        }

        classAndMethod += hiddenClassSuffix; //com.example.OrderService$$Lambda/0x0000000801001234.run
        //till


        int lastDot = classAndMethod.lastIndexOf('.');//lastDot = 59 .run
        String className = lastDot > 0 ? classAndMethod.substring(0, lastDot) : "Unknown";
        String methodName =                                          //className = "com.example.OrderService$$Lambda/0x0000000801001234"
                lastDot >= 0 && lastDot < classAndMethod.length() - 1
                        ? classAndMethod.substring(lastDot + 1) //methodName = "run"
                        : classAndMethod;

        String sourceInfo = s.substring(openParen + 1, closeParen).trim();
        if ("Native Method".equalsIgnoreCase(sourceInfo)) {
            return new ThreadStackFrame(className, methodName, null, -2, true);
        }
        if ("Unknown Source".equalsIgnoreCase(sourceInfo)) {
            return new ThreadStackFrame(className, methodName, null, -1, false);
        }
        int colon = sourceInfo.lastIndexOf(':');
        if (colon > 0) {
            String fileName = sourceInfo.substring(0, colon);
            try {
                int lineNumber = Integer.parseInt(sourceInfo.substring(colon + 1));
                return new ThreadStackFrame(className, methodName, fileName, lineNumber, false);
            } catch (NumberFormatException ignored) {
            }
        }
        return new ThreadStackFrame(
                className, methodName, sourceInfo.isEmpty() ? null : sourceInfo, -1, false);
    }

    @Override
    public String toString() {
        if (isNativeMethod) {
            return className + "." + methodName + "(Native Method)";
        }
        if (fileName != null && lineNumber >= 0) {
            return className + "." + methodName + "(" + fileName + ":" + lineNumber + ")";
        }
        return className + "." + methodName + "(Unknown Source)";
    }
}
