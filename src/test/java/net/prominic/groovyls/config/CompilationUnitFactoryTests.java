package net.prominic.groovyls.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.codehaus.groovy.control.Phases;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.prominic.groovyls.compiler.control.GroovyLSCompilationUnit;
import net.prominic.groovyls.util.FileContentsTracker;

class CompilationUnitFactoryTests {
	@TempDir
	Path workspaceRoot;

	private void writeGroovy(String relativePath) throws Exception {
		Path file = workspaceRoot.resolve(relativePath);
		Files.createDirectories(file.getParent());
		// a unique class per file, so compiling never fails on duplicates
		Files.write(file, ("class C" + Math.abs(relativePath.hashCode()) + " {}").getBytes());
	}

	private List<String> compiledSources() {
		GroovyLSCompilationUnit unit = new CompilationUnitFactory().create(workspaceRoot, new FileContentsTracker());
		// sources stay queued until compilation starts
		unit.compile(Phases.CONVERSION);
		List<String> names = new ArrayList<>();
		unit.iterator().forEachRemaining(source -> names.add(source.getName()));
		return names.stream().map(name -> workspaceRoot.relativize(Path.of(name)).toString().replace('\\', '/'))
				.sorted().collect(Collectors.toList());
	}

	/**
	 * Gradle (build) and Eclipse/jdtls (bin) output folders hold copies of the
	 * sources. Compiling them too reports every class as a duplicate and doubles
	 * the compile work, so only the real sources may be compiled.
	 */
	@Test
	void testSkipsBuildOutputFolders() throws Exception {
		writeGroovy("app/grails-app/services/Real.groovy");
		writeGroovy("app/src/main/groovy/other/Kept.groovy");
		writeGroovy("app/bin/default/grails-app/services/Real.groovy");
		writeGroovy("app/build/generated/Real.groovy");
		writeGroovy("pkg/core/bin/Copy.groovy");

		Assertions.assertEquals(List.of("app/grails-app/services/Real.groovy", "app/src/main/groovy/other/Kept.groovy"),
				compiledSources());
	}
}
