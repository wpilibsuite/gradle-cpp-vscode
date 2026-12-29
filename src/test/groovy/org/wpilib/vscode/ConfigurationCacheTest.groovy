package org.wpilib.vscode

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.GradleRunner
import spock.lang.Specification
import spock.lang.TempDir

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
}
