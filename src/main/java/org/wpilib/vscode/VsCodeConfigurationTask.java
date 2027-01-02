package org.wpilib.vscode;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Set;

import javax.inject.Inject;

import com.google.gson.GsonBuilder;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.wpilib.vscode.tooling.ToolChainGenerator;
import org.wpilib.vscode.tooling.models.ToolChains;

public class VsCodeConfigurationTask extends DefaultTask {
  private final RegularFileProperty configFile;
  private final Property<ToolChainGenerator.Inputs> toolChainInputs;
  private final Provider<Boolean> prettyPrinting;

  @Inject
  public VsCodeConfigurationTask(ObjectFactory factory) {
    configFile = factory.fileProperty();
    var ext = getProject().getExtensions().getByType(VsCodeConfigurationExtension.class);
    toolChainInputs = factory.property(ToolChainGenerator.Inputs.class);
    toolChainInputs.set(getProject().provider(() -> ToolChainGenerator.prepare(ext)));
    toolChainInputs.finalizeValueOnRead();
    dependsOn(toolChainInputs.map(ToolChainGenerator.Inputs::getDependencyRoots));
    prettyPrinting = getProject().provider(ext::getPrettyPrinting);
  }

  @OutputFile
  public RegularFileProperty getConfigFile() {
    return configFile;
  }

  @Input
  public Set<ToolChains> getToolChains() {
    return toolChainInputs.get().resolve();
  }

  @Input
  public boolean getPrettyPrinting() {
    return prettyPrinting.get();
  }

  @TaskAction
  public void generate() {
    Set<ToolChains> toolChains = getToolChains();

    GsonBuilder builder = new GsonBuilder().disableHtmlEscaping();

    if (getPrettyPrinting()) {
      builder.setPrettyPrinting();
    }

    String json = builder.create().toJson(toolChains);

    File file = configFile.getAsFile().get();
    file.getParentFile().mkdirs();

    try (BufferedWriter writer = Files.newBufferedWriter(file.toPath())) {
      writer.append(json);
    } catch (IOException ex) {

    }
  }
}
