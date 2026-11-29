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

import java.util.HashMap;
import java.util.Map;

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

	private static boolean isCalledByDecompiler() {
		for (StackTraceElement element : new Throwable().getStackTrace()) {
			if (element.getClassName().startsWith(DECOMPILER_PACKAGE)) {
				return true;
			}
		}
		return false;
	}
}
