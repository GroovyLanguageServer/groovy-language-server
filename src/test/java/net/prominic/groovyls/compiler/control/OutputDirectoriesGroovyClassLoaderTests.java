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

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OutputDirectoriesGroovyClassLoaderTests {
	@TempDir
	Path tempDir;

	@Test
	void testLoadsClassesAndResourcesOfTheOutputDirectories() throws Exception {
		Path first = tempDir.resolve("first");
		Path second = tempDir.resolve("second");
		compileToDirectory(first, "p/InFirst.groovy", "package p\nclass InFirst {}\n");
		compileToDirectory(second, "q/InSecond.groovy", "package q\nclass InSecond {}\n");
		write(second.resolve("META-INF/thing.txt"), "x");

		OutputDirectoriesGroovyClassLoader loader = new OutputDirectoriesGroovyClassLoader(
				ClassLoader.getSystemClassLoader(), new CompilerConfiguration(), Arrays.asList(first, second));

		Assertions.assertEquals("p.InFirst", loader.loadClass("p.InFirst").getName());
		Assertions.assertEquals(loader, loader.loadClass("q.InSecond").getClassLoader());
		Assertions.assertNotNull(loader.getResource("META-INF/thing.txt"));
		Assertions.assertTrue(Collections.list(loader.getResources("META-INF/thing.txt")).size() >= 1);
		Assertions.assertThrows(ClassNotFoundException.class, () -> loader.loadClass("p.Missing"));
		Assertions.assertNull(loader.getResource("p/Missing.class"));
	}

	@Test
	void testURLsContainTheOutputDirectories() throws Exception {
		Path dir = tempDir.resolve("out");
		Files.createDirectories(dir);
		OutputDirectoriesGroovyClassLoader loader = new OutputDirectoriesGroovyClassLoader(
				ClassLoader.getSystemClassLoader(), new CompilerConfiguration(), Collections.singletonList(dir));
		URL expected = dir.toUri().toURL();
		Assertions.assertTrue(Arrays.asList(loader.getURLs()).contains(expected));
	}

	@Test
	void testMissingDirectoryIsIgnored() throws Exception {
		OutputDirectoriesGroovyClassLoader loader = new OutputDirectoriesGroovyClassLoader(
				ClassLoader.getSystemClassLoader(), new CompilerConfiguration(),
				Collections.singletonList(tempDir.resolve("missing")));
		Assertions.assertThrows(ClassNotFoundException.class, () -> loader.loadClass("p.Anything"));
	}

	private static void write(Path file, String contents) throws IOException {
		Files.createDirectories(file.getParent());
		Files.write(file, contents.getBytes(StandardCharsets.UTF_8));
	}

	private static void compileToDirectory(Path targetDirectory, String name, String source) throws IOException {
		Files.createDirectories(targetDirectory);
		CompilerConfiguration config = new CompilerConfiguration();
		config.setTargetDirectory(targetDirectory.toFile());
		CompilationUnit unit = new CompilationUnit(config);
		unit.addSource(name, source);
		unit.compile();
	}
}
