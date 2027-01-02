package org.wpilib.vscode.compilecommands;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import javax.inject.Inject;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.language.nativeplatform.tasks.AbstractNativeSourceCompileTask;
import org.gradle.nativeplatform.BuildType;
import org.wpilib.vscode.tooling.NativeSourceFiles;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

@UntrackedTask(because = "Always want to rerun")
public abstract class BinaryCompileCommandsTask extends DefaultTask {

    // Keep the compile task out of the configuration cache.
    private final transient Property<AbstractNativeSourceCompileTask> compileTask;
    private final transient Property<BuildType> buildType;
    private final File projectDir;
    private final File gradleUserHome;
    private final Provider<NativeCompileSpec> compiler;

    @Inject
    public BinaryCompileCommandsTask() {
        projectDir = getProject().getProjectDir();
        gradleUserHome = getProject().getGradle().getGradleUserHomeDir();
        compileTask = getProject().getObjects().property(AbstractNativeSourceCompileTask.class);
        compileTask.finalizeValueOnRead();
        buildType = getProject().getObjects().property(BuildType.class);

        // Keep producer dependencies intact. Gradle evaluates project providers when storing the cache.
        var objects = getProject().getObjects();
        getSources().from(compileTask.map(task -> NativeSourceFiles.sources(objects, task.getSource())));
        getSystemIncludes().from(compileTask.map(task ->
                NativeSourceFiles.systemIncludes(objects, task.getSystemIncludes())));
        getCompilerArgs().set(compileTask.flatMap(AbstractNativeSourceCompileTask::getCompilerArgs));
        compiler = getProject().provider(() -> NativeCompileSpec.compilerSettings(compileTask.get(), buildType.get()));
    }

    @Internal
    public Property<AbstractNativeSourceCompileTask> getCompileTask() {
        return compileTask;
    }

    @Internal
    public Property<BuildType> getBuildType() {
        return buildType;
    }

    @InputFiles
    public abstract ConfigurableFileCollection getSources();

    @InputFiles
    public abstract ConfigurableFileCollection getIncludes();

    @InputFiles
    public abstract ConfigurableFileCollection getSystemIncludes();

    @Input
    public abstract ListProperty<String> getCompilerArgs();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void execute() throws IOException {
        NativeCompileSpec spec = compiler.get();
        spec.addInputs(gradleUserHome, getIncludes(), getSystemIncludes(), getCompilerArgs().get());
        List<String> arguments = new ArrayList<>();
        arguments.add(spec.getCompileTool().getAbsolutePath());
        arguments.addAll(spec.getTransformer().transform(spec));

        File ccFile = getOutputDirectory().file(CompileCommand.COMPILE_COMMANDS_FILE_NAME).get().getAsFile();

        List<CompileCommand> commands = new ArrayList<>();

        for (File f : getSources()) {
            CompileCommand c = new CompileCommand();
            c.directory = projectDir.getAbsolutePath();
            c.file = f.getAbsolutePath();
            c.output = spec.getNamingScheme().map(f).getAbsolutePath();
            c.arguments = new ArrayList<>(arguments);
            c.arguments.add("-o");
            c.arguments.add(c.output);
            c.arguments.add(c.file);
            commands.add(c);
        }

        GsonBuilder builder = new GsonBuilder().disableHtmlEscaping();
        builder.setPrettyPrinting();
        Gson gson = builder.create();
        String json = gson.toJson(commands);
        Files.writeString(ccFile.toPath(), json);

        File platformFile = getOutputDirectory().file(CompileCommand.TARGET_PLATFORM_FILE_NAME).get().getAsFile();
        Files.writeString(platformFile.toPath(), spec.getTargetPlatform().getName() + spec.getBuildType().getName());
    }
}
