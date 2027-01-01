package org.wpilib.vscode

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

import static org.gradle.testkit.runner.TaskOutcome.SUCCESS

class ConfigurationCacheTest extends Specification {
  @TempDir File projectDir
  File buildFile
  File sources

  def setup() {
    new File(projectDir, 'settings.gradle').text = "rootProject.name = 'sample'"
    buildFile = new File(projectDir, 'build.gradle')
    buildFile.text = '''
      plugins {
        id 'cpp'
        id 'org.wpilib.GradleVsCode'
      }
      model { components { main(NativeExecutableSpec) {} } }
    '''
    sources = new File(projectDir, 'src/main/cpp')
    sources.mkdirs()
    new File(sources, 'main.cpp').text = 'int main() { return 0; }'
  }

  private GradleRunner runner(String... tasks) {
    runnerWithCacheMode('--configuration-cache', *tasks)
  }

  private GradleRunner runnerWithCacheMode(String cacheMode, String... tasks) {
    GradleRunner.create().withProjectDir(projectDir).withPluginClasspath()
        .withArguments(*tasks, '--offline', cacheMode, '--configuration-cache-problems=fail')
  }

  private List compilationDatabases() {
    def platforms = new File(projectDir, 'build/TargetedCompileCommands').listFiles()
    assert platforms
    platforms.collect {
      def entries = new JsonSlurper().parse(new File(it, 'compile_commands.json'))
      assert entries
      entries
    }
  }

  def "compile commands include new sources when the configuration is reused"() {
    given:
    def runner = runner('clean', 'build', 'generateVsCodeConfig', 'generateCompileCommands')

    when:
    runner.build()
    new File(sources, 'extra.cpp').text = 'int extra() { return 1; }'
    def result = runner.build()

    then:
    result.output.contains('Configuration cache entry reused')
    result.task(':generateVsCodeConfig').outcome == SUCCESS
    new File(projectDir, 'build/vscodeconfig.json').text.contains('main')
    compilationDatabases().every { entries ->
      entries.collect { new File(it.file).name }.toSet() == ['main.cpp', 'extra.cpp'] as Set
    }
  }

  def "compile commands read generated flags again on cache reuse for #tasks"() {
    given:
    buildFile << '''
      abstract class WriteFlag extends DefaultTask {
        @InputFile abstract RegularFileProperty getInputFile()
        @OutputFile abstract RegularFileProperty getFlagFile()

        @TaskAction void generate() {
          flagFile.get().asFile.text = inputFile.get().asFile.text
        }
      }
      def generator = tasks.register('writeFlag', WriteFlag) {
        inputFile = layout.projectDirectory.file('flag.txt')
        flagFile = layout.buildDirectory.file('flag.txt')
      }
      def flag = generator.flatMap { it.flagFile }.map { it.asFile.text.trim() }
      model {
        tasks {
          withType(org.gradle.language.cpp.tasks.CppCompile) { compilerArgs.add(flag) }
        }
      }
    '''
    def input = new File(projectDir, 'flag.txt')
    def runner = runner(*tasks)

    when:
    input.text = '-DVERSION=1'
    runner.build()

    then:
    compilationDatabases().flatten().every { '-DVERSION=1' in it.arguments }

    when:
    input.text = '-DVERSION=2'
    def result = runner.build()

    then:
    result.output.contains('Configuration cache entry reused')
    compilationDatabases().flatten().every { '-DVERSION=2' in it.arguments && !('-DVERSION=1' in it.arguments) }

    where:
    tasks << [['generateCompileCommands'], ['build', 'generateCompileCommands']]
  }

  def "VS Code resolves generated #kind directories with #cacheMode"() {
    given:
    def original = new File(projectDir, 'templates/first')
    original.mkdirs()
    new File(original, filename).text = '// Generated file'
    buildFile << """
      def generator = tasks.register('generateFiles', Copy) {
        from 'templates'
        into layout.buildDirectory.dir('generated')
      }
      def dirs = files('build/generated/first', 'build/generated/second').filter { it.isDirectory() }
      def shared = objects.sourceDirectorySet('shared', 'shared')
      shared.srcDir 'src/shared'
      model {
        components {
          main {
            sources {
              cpp {
                source.srcDir 'src/main/cpp'
                exportedHeaders.srcDir 'src/main/headers'
                ${kind}.source shared
                ${kind}.srcDir dirs
              }
            }
          }
        }
      }
      tasks.named('generateVsCodeConfig') { dependsOn generator }
    """
    def generate = runnerWithCacheMode(cacheMode, 'generateVsCodeConfig')

    when:
    def result = generate.build()

    then:
    result.task(':generateFiles').outcome == SUCCESS
    verifyGeneratedDirectory(kind, 'first')

    when:
    // Start with no generated directories again, but generate a different one.
    runner('clean').build()
    assert original.renameTo(new File(projectDir, 'templates/second'))
    def repeat = generate.build()

    then:
    if (cacheMode == '--configuration-cache') {
      assert repeat.output.contains('Configuration cache entry reused')
    }
    repeat.task(':generateFiles').outcome == SUCCESS
    verifyGeneratedDirectory(kind, 'second')

    where:
    kind              | filename    | cacheMode
    'source'          | 'extra.cpp' | '--no-configuration-cache'
    'exportedHeaders' | 'extra.h'   | '--no-configuration-cache'
    'source'          | 'extra.cpp' | '--configuration-cache'
    'exportedHeaders' | 'extra.h'   | '--configuration-cache'
  }

  private void verifyGeneratedDirectory(String kind, String generated) {
    def main = kind == 'source' ? 'src/main/cpp' : 'src/main/headers'
    def expected = [main, 'src/shared', "build/generated/$generated"].collect {
      new File(projectDir, it).canonicalPath + File.separator
    }
    def config = new JsonSlurper().parse(new File(projectDir, 'build/vscodeconfig.json'))
    assert config
    config.each { platform ->
      def dirs = platform.binaries.first().sourceSets.first()[kind].srcDirs
      assert dirs.toSet() == expected.toSet()
      assert platform.sourceBinaries.any { it.source.srcDirs == dirs }
    }
  }

  def "#task follows shared source and exported header directory views via #view"() {
    given:
    def original = new File(projectDir, 'templates/first')
    new File(original, 'cpp').mkdirs()
    new File(original, 'include').mkdirs()
    new File(original, 'cpp/extra.cpp').text = 'int extra() { return 1; }'
    new File(original, 'include/extra.h').text = 'int extra();'
    new File(original, 'cpp/ignored.cpp').text = '// Excluded by the source set'
    def ignored = new File(projectDir, 'src/ignored')
    ignored.mkdirs()
    new File(ignored, 'unwanted.cpp').text = '// Excluded by the directory filter'
    buildFile << """
      def generator = tasks.register('generateFiles', Copy) {
        from 'templates'
        into layout.buildDirectory.dir('generated')
      }
      def directoryView = { name ->
        def shared = objects.sourceDirectorySet(name, name)
        shared.srcDir 'src/shared'
        def generated = files('build/generated/first/' + name, 'build/generated/second/' + name)
        shared.srcDir generated.filter { it.isDirectory() }
        def dirs = ${view}
        // Exercise builtBy on the wrapper as well as on the original collection.
        if (dirs instanceof ConfigurableFileCollection) {
          dirs.builtBy(generator)
        } else {
          generated.builtBy(generator)
        }
        return dirs
      }
      def cppDirs = directoryView('cpp')
      def headerDirs = directoryView('include')
      model {
        components {
          main {
            sources {
              cpp {
                source.srcDir 'src/main/cpp'
                source.srcDir cppDirs
                source.include '**/*.cpp'
                source.exclude { it.name == 'ignored.cpp' }
                exportedHeaders.srcDir 'src/main/headers'
                exportedHeaders.srcDir headerDirs
              }
            }
          }
        }
      }
    """
    def generate = runner(task)

    when:
    def result = generate.build()

    then:
    result.task(':generateFiles').outcome == SUCCESS
    verifySharedDirectories(task, 'first')

    when:
    runner('clean').build()
    assert original.renameTo(new File(projectDir, 'templates/second'))
    def repeat = generate.build()

    then:
    repeat.output.contains('Configuration cache entry reused')
    repeat.task(':generateFiles').outcome == SUCCESS
    verifySharedDirectories(task, 'second')

    where:
    [task, view] << [['generateVsCodeConfig', 'generateCompileCommands'], [
        'shared.sourceDirectories',
        'files(shared.sourceDirectories)',
        'files(shared.sourceDirectories).elements',
        'shared.sourceDirectories.elements',
        'files(shared.sourceDirectories, "src/ignored").filter { it.name != "ignored" }.elements',
        '(files(shared.sourceDirectories, "src/ignored") - files("src/ignored")).elements',
        '(files("src/ignored") + shared.sourceDirectories).filter { it.name != "ignored" }',
        '(shared.sourceDirectories + files("src/ignored")) - files("src/ignored")',
        'providers.provider { shared.sourceDirectories }'
    ]].combinations()
  }

  private void verifySharedDirectories(String task, String name) {
    if (task == 'generateVsCodeConfig') {
      verifyGeneratedDirectory('source', "$name/cpp")
      verifyGeneratedDirectory('exportedHeaders', "$name/include")
    } else {
      def generated = new File(projectDir, "build/generated/$name")
      def expected = [new File(sources, 'main.cpp'), new File(generated, 'cpp/extra.cpp')]*.canonicalPath
      def header = new File(generated, 'include').canonicalPath
      compilationDatabases().each { entries ->
        assert entries*.file.toSet() == expected.toSet()
        assert entries.every { header in it.arguments || "/I$header".toString() in it.arguments }
      }
    }
  }

  def "mapped directory providers retain their transformations with #cacheMode"() {
    given:
    def root = new File(projectDir, 'src/shared')
    ['cpp', 'include', 'unused'].each { new File(root, it).mkdirs() }
    new File(root, 'cpp/extra.cpp').text = '// Extra source'
    new File(root, 'include/extra.h').text = '// Header'
    new File(root, 'unused/other.cpp').text = '// Outside the mapped directory'
    buildFile << '''
      def shared = objects.sourceDirectorySet('shared', 'shared')
      shared.srcDir 'src/shared'
      def roots = files(shared.sourceDirectories)
      def cppDirs = roots.elements.map { dirs -> dirs.collect { new File(it.asFile, 'cpp') } }
      def headerDirs = roots.elements.map { dirs -> dirs.collect { new File(it.asFile, 'include') } }
      model { components { main { sources { cpp {
        source.srcDir 'src/main/cpp'
        source.srcDir cppDirs
        exportedHeaders.srcDir headerDirs
      } } } } }
    '''
    def generate = runnerWithCacheMode(cacheMode, 'clean', 'generateVsCodeConfig', 'generateCompileCommands')

    when:
    generate.build()

    then:
    verifyDirectories('src/shared/cpp', 'src/shared/include', 'src/shared')

    when:
    def repeat = generate.build()

    then:
    if (cacheMode == '--configuration-cache') {
      assert repeat.output.contains('Configuration cache entry reused')
    }
    verifyDirectories('src/shared/cpp', 'src/shared/include', 'src/shared')

    where:
    cacheMode << ['--no-configuration-cache', '--configuration-cache']
  }

  def "subtracted directory views only run the left producer with #cacheMode"() {
    given:
    ['kept', 'excluded'].each { new File(projectDir, "templates/$it").mkdirs() }
    new File(projectDir, 'templates/kept/extra.cpp').text = '// Extra source'
    new File(projectDir, 'templates/excluded/other.cpp').text = '// Excluded source'
    buildFile << '''
      def generator = tasks.register('generateFiles', Copy) {
        from 'templates'
        into layout.buildDirectory.dir('generated')
      }
      def excludedTask = tasks.register('generateExcluded') {
        // Depending on this task while generating the config would create a cycle.
        dependsOn 'generateVsCodeConfig'
      }
      def excluded = objects.sourceDirectorySet('excluded', 'excluded')
      excluded.srcDir files('build/generated/excluded').builtBy(excludedTask).filter { it.isDirectory() }
      def allDirs = files('build/generated/kept', 'build/generated/excluded').builtBy(generator)
      def active = allDirs - excluded.sourceDirectories
      model { components { main { sources { cpp {
        source.srcDir 'src/main/cpp'
        source.srcDir active
        exportedHeaders.srcDir active
      } } } } }
    '''
    def generate = runnerWithCacheMode(cacheMode, 'generateVsCodeConfig', 'generateCompileCommands')

    when:
    def result = generate.build()

    then:
    result.task(':generateFiles').outcome == SUCCESS
    result.task(':generateExcluded') == null
    verifyDirectories('build/generated/kept', 'build/generated/kept', 'build/generated/excluded')

    when:
    runner('clean').build()
    def repeat = generate.build()

    then:
    if (cacheMode == '--configuration-cache') {
      assert repeat.output.contains('Configuration cache entry reused')
    }
    repeat.task(':generateFiles').outcome == SUCCESS
    repeat.task(':generateExcluded') == null
    verifyDirectories('build/generated/kept', 'build/generated/kept', 'build/generated/excluded')

    where:
    cacheMode << ['--no-configuration-cache', '--configuration-cache']
  }

  private void verifyDirectories(String cppDir, String headerDir, String unwantedDir) {
    def cpp = new File(projectDir, cppDir)
    def sourceDirs = [sources, cpp].collect { it.canonicalPath + File.separator }
    def header = new File(projectDir, headerDir).canonicalPath
    def unwanted = new File(projectDir, unwantedDir).canonicalPath
    def config = new JsonSlurper().parse(new File(projectDir, 'build/vscodeconfig.json'))
    assert config
    config.each { platform ->
      def sourceSet = platform.binaries.first().sourceSets.first()
      assert sourceSet.source.srcDirs.toSet() == sourceDirs.toSet()
      assert sourceSet.exportedHeaders.srcDirs == [header + File.separator]
    }
    def expected = [new File(sources, 'main.cpp'), new File(cpp, 'extra.cpp')]*.canonicalPath
    compilationDatabases().each { entries ->
      assert entries*.file.toSet() == expected.toSet()
      entries.each { command ->
        def arguments = command.arguments.collect { it.replaceFirst('^/I', '') }
        assert header in arguments
        assert !(unwanted in arguments)
      }
    }
  }

  def "#task resolves generated headers for a linked native library built by its #producer"() {
    given:
    def original = new File(projectDir, 'templates/first')
    original.mkdirs()
    new File(original, 'math.h').text = 'int answer();'
    ['math', 'other'].each { component ->
      def dir = new File(projectDir, "src/$component/cpp")
      dir.mkdirs()
      new File(dir, "${component}.cpp").text = '// Source'
    }
    buildFile << """
      def generator = tasks.register('generateHeaders', Copy) {
        from 'templates'
        into layout.buildDirectory.dir('generated')
      }
      def generated = files('build/generated/first', 'build/generated/second')
          ${producer == 'directory' ? '.builtBy(generator)' : ''}.filter { it.isDirectory() }
      model {
        components {
          math(NativeLibrarySpec) {
            sources {
              cpp {
                ${producer == 'source set' ? 'builtBy generator' : ''}
                exportedHeaders.srcDir generated
                exportedHeaders.srcDir 'src/math/headers'
              }
            }
          }
          main { binaries.all { lib library: 'math', linkage: 'static' } }
          other(NativeExecutableSpec) {}
        }
      }
    """
    def generate = runner(task)

    when:
    def result = generate.build()

    then:
    result.task(':generateHeaders').outcome == SUCCESS
    verifyLinkedHeaders(task, 'first')

    when:
    runner('clean').build()
    assert original.renameTo(new File(projectDir, 'templates/second'))
    def repeat = generate.build()

    then:
    repeat.output.contains('Configuration cache entry reused')
    repeat.task(':generateHeaders').outcome == SUCCESS
    verifyLinkedHeaders(task, 'second')

    where:
    [task, producer] << [['generateVsCodeConfig', 'generateCompileCommands'], ['directory', 'source set']].combinations()
  }

  private void verifyLinkedHeaders(String task, String name) {
    def generated = new File(projectDir, "build/generated/$name").canonicalPath
    def headers = new File(projectDir, 'src/math/headers').canonicalPath
    if (task == 'generateVsCodeConfig') {
      def config = new JsonSlurper().parse(new File(projectDir, 'build/vscodeconfig.json'))
      assert config
      config.each { platform ->
        def expected = [generated, headers].collect { it + File.separator }
        assert platform.binaries.find { it.componentName == 'main' }.libHeaders == expected
        assert platform.binaries.find { it.componentName == 'other' }.libHeaders.empty
        assert platform.allLibHeaders == expected
        assert platform.allLibFiles == expected
      }
    } else {
      compilationDatabases().each { entries ->
        assert entries.collect { new File(it.file).name }.toSet() == ['main.cpp', 'math.cpp', 'other.cpp'] as Set
        entries.each { command ->
          def includes = command.arguments.collect { it.replaceFirst('^/I', '') }
          if (new File(command.file).name == 'other.cpp') {
            assert !(generated in includes)
          } else {
            assert includes.indexOf(generated) >= 0
            assert includes.indexOf(generated) < includes.indexOf(headers)
          }
        }
      }
    }
  }

  def "#task resolves generated #kind from directory views"() {
    given:
    def original = new File(projectDir, 'templates/first')
    original.mkdirs()
    new File(original, 'header.h').text = '// Generated'
    buildFile << '''
      def generator = tasks.register('generateFiles', Copy) {
        from 'templates'
        into layout.buildDirectory.dir('generated')
      }
      def headers = objects.sourceDirectorySet('headers', 'headers')
      headers.srcDir files('build/generated/first', 'build/generated/second')
          .builtBy(generator).filter { it.isDirectory() }
    '''
    if (kind == 'system includes') {
      buildFile << '''
        model { tasks { withType(org.gradle.language.cpp.tasks.CppCompile) {
          systemIncludes.from(headers.sourceDirectories)
        } } }
      '''
    } else {
      buildFile << '''
        class Library implements NativeDependencySet, org.wpilib.vscode.dependencies.SourceContainingNativeDependencySet {
          FileCollection includeRoots, sourceRoots, linkFiles, runtimeFiles
        }
        def sources = objects.sourceDirectorySet('sources', 'sources')
        sources.srcDir files('build/generated/first/src', 'build/generated/second/src')
            .builtBy(generator).filter { it.isDirectory() }
        def library = new Library(includeRoots: headers.sourceDirectories, sourceRoots: sources.sourceDirectories,
            linkFiles: files(), runtimeFiles: files())
        model { components { main { binaries.all { lib library } } } }
      '''
      new File(original, 'src').mkdirs()
      new File(original, 'src/extra.cpp').text = '// Generated'
    }
    def generate = runner(task)

    when:
    def result = generate.build()

    then:
    result.task(':generateFiles').outcome == SUCCESS
    verifyDirectoryViews(task, 'first')

    when:
    runner('clean').build()
    assert original.renameTo(new File(projectDir, 'templates/second'))
    def repeat = generate.build()

    then:
    repeat.output.contains('Configuration cache entry reused')
    repeat.task(':generateFiles').outcome == SUCCESS
    verifyDirectoryViews(task, 'second')

    where:
    task                      | kind
    'generateVsCodeConfig'    | 'custom dependency roots'
    'generateCompileCommands' | 'system includes'
  }

  private void verifyDirectoryViews(String task, String name) {
    def directory = new File(projectDir, "build/generated/$name")
    if (task == 'generateCompileCommands') {
      def header = directory.canonicalPath
      compilationDatabases().flatten().each { command ->
        def i = command.arguments.indexOf(header)
        assert (i > 0 && command.arguments[i - 1] == '-isystem') || "/I$header".toString() in command.arguments
      }
    } else {
      def header = directory.canonicalPath + File.separator
      def source = new File(directory, 'src').canonicalPath + File.separator
      def config = new JsonSlurper().parse(new File(projectDir, 'build/vscodeconfig.json'))
      assert config
      config.each { platform ->
        assert platform.binaries.first().libHeaders == [header]
        assert platform.allLibHeaders == [header]
        assert platform.allLibSources == [source]
        assert platform.allLibFiles.toSet() == [header, source] as Set
      }
    }
  }

  def "#task resolves generated dependency roots after their producer runs"() {
    given:
    buildFile << '''
      abstract class GenerateLibrary extends DefaultTask {
        @OutputDirectory abstract DirectoryProperty getOutputDir()

        @TaskAction void generate() {
          outputDir.dir('include').get().asFile.mkdirs()
          outputDir.dir('extra').get().asFile.mkdirs()
          outputDir.dir('src').get().asFile.mkdirs()
        }
      }
      class Library implements NativeDependencySet, org.wpilib.vscode.dependencies.SourceContainingNativeDependencySet {
        FileCollection includeRoots, sourceRoots, linkFiles, runtimeFiles
      }
      def generator = tasks.register('generateLibrary', GenerateLibrary) {
        outputDir = layout.buildDirectory.dir('generated')
      }
      def root = generator.flatMap { it.outputDir }
      def extra = files(layout.buildDirectory.dir('generated/extra')).builtBy(generator).filter { it.isDirectory() }
      def library = new Library(
          includeRoots: files(root.map { it.dir('include') }, extra),
          sourceRoots: files(root.map { it.dir('src') }),
          linkFiles: files(), runtimeFiles: files())
      model { components { main { binaries.all { lib library } } } }
    '''
    def runner = runner('clean', task)

    when:
    runner.build()

    then:
    verifyLibraryPaths(task)

    when:
    def result = runner.build()

    then:
    result.output.contains('Configuration cache entry reused')
    result.task(':generateLibrary').outcome == SUCCESS
    verifyLibraryPaths(task)

    where:
    task << ['generateVsCodeConfig', 'generateCompileCommands']
  }

  private void verifyLibraryPaths(String task) {
    def headers = ['include', 'extra'].collect { new File(projectDir, "build/generated/$it").canonicalPath }
    if (task == 'generateCompileCommands') {
      compilationDatabases().flatten().each { command ->
        headers.each { header ->
          assert header in command.arguments || "/I$header".toString() in command.arguments
        }
      }
      return
    }

    def source = new File(projectDir, 'build/generated/src').canonicalPath + File.separator
    def config = new JsonSlurper().parse(new File(projectDir, 'build/vscodeconfig.json'))
    assert config
    config.each { platform ->
      assert platform.allLibSources == [source]
      assert source in platform.allLibFiles
      headers.each { header ->
        assert header + File.separator in platform.allLibHeaders
        assert header + File.separator in platform.allLibFiles
        assert header + File.separator in platform.binaries.first().libHeaders
      }
    }
  }
}
