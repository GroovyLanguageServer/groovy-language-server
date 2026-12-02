////////////////////////////////////////////////////////////////////////////////
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License
////////////////////////////////////////////////////////////////////////////////
package net.prominic.groovyls.compiler.control;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.control.ClassNodeResolver;
import org.codehaus.groovy.control.CompilationUnit;

/**
 * Classes on the classpath (for example the compiled output of the other
 * modules of a workspace) are read from their bytecode, and Groovy fails with
 * NoClassDefFoundError when a type referenced by their signatures is not on the
 * classpath too, which aborts the whole compilation.
 *
 * When the bytecode reader asks for a type that can't be found, this resolver
 * answers with a placeholder class node instead, so that the class can still be
 * used. Lookups made by the compiler while resolving names in source code are
 * not affected: they must still fail for missing types.
 */
public class LenientClassNodeResolver extends ClassNodeResolver {
	private static final String DECOMPILER_PACKAGE = "org.codehaus.groovy.ast.decompiled.";

	private final Map<String, ClassNode> placeholders = new HashMap<>();

	@Override
	public LookupResult resolveName(String name, CompilationUnit compilationUnit) {
		LookupResult result = super.resolveName(name, compilationUnit);
		if (result != null || !isCalledByDecompiler()) {
			return result;
		}
		ClassNode placeholder = placeholders.computeIfAbsent(name, ClassHelper::makeWithoutCaching);
		return new LookupResult(null, placeholder);
	}

	/**
	 * The bytecode reader calls resolveName() directly, so its frame is among
	 * the first few. Looking at only those keeps the check cheap: the compiler
	 * misses many names while resolving source code.
	 */
	private static boolean isCalledByDecompiler() {
		if (STACK_WALKER != null) {
			try {
				return (Boolean) STACK_WALKER_WALK.invoke(STACK_WALKER, WALK_FUNCTION);
			} catch (ReflectiveOperationException | RuntimeException e) {
				// fall back to the stack trace
			}
		}
		StackTraceElement[] elements = new Throwable().getStackTrace();
		for (int i = 0; i < elements.length && i < MAX_CALLER_DEPTH; i++) {
			if (elements[i].getClassName().startsWith(DECOMPILER_PACKAGE)) {
				return true;
			}
		}
		return false;
	}

	private static final int MAX_CALLER_DEPTH = 8;

	// java.lang.StackWalker (Java 9+) through reflection, since this project
	// targets Java 8: it reads only the frames it needs, unlike a stack trace
	private static final Object STACK_WALKER;
	private static final Method STACK_WALKER_WALK;
	private static final Method STACK_FRAME_GET_CLASS_NAME;
	private static final Function<Stream<?>, Boolean> WALK_FUNCTION = frames -> frames.limit(MAX_CALLER_DEPTH)
			.anyMatch(LenientClassNodeResolver::isDecompilerFrame);

	private static boolean isDecompilerFrame(Object stackFrame) {
		try {
			return ((String) STACK_FRAME_GET_CLASS_NAME.invoke(stackFrame)).startsWith(DECOMPILER_PACKAGE);
		} catch (ReflectiveOperationException e) {
			return false;
		}
	}

	static {
		Object walker = null;
		Method walk = null;
		Method getClassName = null;
		try {
			Class<?> walkerClass = Class.forName("java.lang.StackWalker");
			walker = walkerClass.getMethod("getInstance").invoke(null);
			walk = walkerClass.getMethod("walk", Function.class);
			getClassName = Class.forName("java.lang.StackWalker$StackFrame").getMethod("getClassName");
		} catch (ReflectiveOperationException | RuntimeException e) {
			walker = null;
		}
		STACK_WALKER = walker;
		STACK_WALKER_WALK = walk;
		STACK_FRAME_GET_CLASS_NAME = getClassName;
	}
}
