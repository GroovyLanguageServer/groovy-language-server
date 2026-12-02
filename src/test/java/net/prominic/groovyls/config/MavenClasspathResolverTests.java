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
package net.prominic.groovyls.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenClasspathResolverTests {
	@TempDir
	Path tempDir;

	private Path workspaceRoot;
	private Path module;
	private Path jar1;
	private Path jar2;
	private Path cacheDirectory;

	@BeforeEach
	void setup() throws IOException {
		workspaceRoot = tempDir.resolve("workspace").toAbsolutePath().normalize();
		write(workspaceRoot.resolve("pom.xml"), "<project/>");
		module = workspaceRoot.resolve("module");
		write(module.resolve("pom.xml"), "<project/>");
		jar1 = tempDir.resolve("repo/one.jar");
		jar2 = tempDir.resolve("repo/two.jar");
		write(jar1, "");
		write(jar2, "");
		cacheDirectory = tempDir.resolve("cache");
	}

	/** A resolver that writes the given classpath instead of running Maven. */
	private class FakeResolver extends MavenClasspathResolver {
		final AtomicInteger runs = new AtomicInteger();
		final AtomicBoolean fail = new AtomicBoolean();
		final BlockingQueue<Path> resolved = new LinkedBlockingQueue<>();

		FakeResolver() {
			super(cacheDirectory);
			setListener(resolved::add);
		}

		@Override
		protected boolean runMaven(Path workspace, Path moduleRoot, Path outputFile, Path logFile) {
			runs.incrementAndGet();
			if (fail.get()) {
				return false;
			}
			try {
				write(outputFile, jar1 + File.pathSeparator + jar2);
			} catch (IOException e) {
				return false;
			}
			return true;
		}
	}

	@Test
	void testClasspathIsResolvedInTheBackground() throws Exception {
		FakeResolver resolver = new FakeResolver();
		Assertions.assertEquals(Collections.emptyList(), resolver.getClasspath(workspaceRoot, module));
		Assertions.assertEquals(module, resolver.resolved.poll(10, TimeUnit.SECONDS));
		List<Path> jars = resolver.getClasspath(workspaceRoot, module);
		Assertions.assertEquals(java.util.Arrays.asList(jar1, jar2), jars);
		Assertions.assertEquals(1, resolver.runs.get());
	}

	@Test
	void testClasspathIsReadFromTheCacheOfAnotherResolver() throws Exception {
		FakeResolver first = new FakeResolver();
		first.getClasspath(workspaceRoot, module);
		Assertions.assertNotNull(first.resolved.poll(10, TimeUnit.SECONDS));

		FakeResolver second = new FakeResolver();
		Assertions.assertEquals(java.util.Arrays.asList(jar1, jar2), second.getClasspath(workspaceRoot, module));
		Assertions.assertEquals(0, second.runs.get());
	}

	@Test
	void testChangedParentPomRunsMavenAgain() throws Exception {
		FakeResolver resolver = new FakeResolver();
		resolver.getClasspath(workspaceRoot, module);
		Assertions.assertNotNull(resolver.resolved.poll(10, TimeUnit.SECONDS));

		Path parentPom = workspaceRoot.resolve("pom.xml");
		write(parentPom, "<project><version>2</version></project>");
		Files.setLastModifiedTime(parentPom, FileTime.fromMillis(System.currentTimeMillis() + 60_000));
		// the previous jars are used while Maven runs again
		Assertions.assertEquals(java.util.Arrays.asList(jar1, jar2), resolver.getClasspath(workspaceRoot, module));
		long deadline = System.currentTimeMillis() + 10_000;
		while (resolver.runs.get() < 2 && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		Assertions.assertEquals(2, resolver.runs.get());
	}

	@Test
	void testFailureIsNotRetriedUntilAPomChanges() throws Exception {
		FakeResolver resolver = new FakeResolver();
		resolver.fail.set(true);
		resolver.getClasspath(workspaceRoot, module);
		long deadline = System.currentTimeMillis() + 10_000;
		while (resolver.runs.get() < 1 && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		Thread.sleep(200);
		Assertions.assertEquals(Collections.emptyList(), resolver.getClasspath(workspaceRoot, module));
		Thread.sleep(200);
		Assertions.assertEquals(1, resolver.runs.get());
		Assertions.assertTrue(resolver.resolved.isEmpty());
	}

	@Test
	void testModuleWithoutPomIsIgnored() throws Exception {
		Path gradleModule = workspaceRoot.resolve("gradle-module");
		write(gradleModule.resolve("build.gradle"), "");
		FakeResolver resolver = new FakeResolver();
		Assertions.assertEquals(Collections.emptyList(), resolver.getClasspath(workspaceRoot, gradleModule));
		Thread.sleep(200);
		Assertions.assertEquals(0, resolver.runs.get());
	}

	@Test
	void testMissingEntriesAreSkipped() {
		String classpath = jar1 + File.pathSeparator + tempDir.resolve("missing.jar") + File.pathSeparator;
		Assertions.assertEquals(Collections.singletonList(jar1), MavenClasspathResolver.parseClasspath(classpath));
	}

	@Test
	void testWrapperOfAParentFolderIsUsed() throws IOException {
		String wrapper = File.separatorChar == '\\' ? "mvnw.cmd" : "mvnw";
		write(workspaceRoot.resolve(wrapper), "");
		Assertions.assertEquals(Collections.singletonList(workspaceRoot.resolve(wrapper).toString()),
				MavenClasspathResolver.getMavenCommand(workspaceRoot, module));
	}

	private static void write(Path file, String contents) throws IOException {
		Files.createDirectories(file.getParent());
		Files.write(file, contents.getBytes(StandardCharsets.UTF_8));
	}
}
