package dev.unifiedrenderer.integration.features.performance;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** Calls into a library of the system that is there or not. All of them return a number, of which 0 is success. */
final class Native {
    private final SymbolLookup symbols;

    /** @throws IllegalArgumentException when the computer does not have it */
    Native(String library) { symbols = SymbolLookup.libraryLookup(library, Arena.global()); }

    MethodHandle call(String name, MemoryLayout... arguments) {
        return Linker.nativeLinker().downcallHandle(symbols.find(name).orElseThrow(() -> new IllegalArgumentException(name)), FunctionDescriptor.of(ValueLayout.JAVA_INT, arguments));
    }
}
