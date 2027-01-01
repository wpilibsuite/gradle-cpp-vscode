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
