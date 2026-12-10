/*
 * Copyright 2015 ksmith.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jenkinsci.plugins.vsphere;

import static org.jenkinsci.plugins.vsphere.tools.PermissionUtils.throwUnlessUserHasPermissionToConfigureCloud;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.plugins.credentials.domains.SchemeRequirement;
import com.vmware.vim25.OptionValue;
import com.vmware.vim25.VirtualMachineConfigInfo;
import com.vmware.vim25.VirtualMachineSnapshotInfo;
import com.vmware.vim25.mo.VirtualMachine;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.DescriptorExtensionList;
import hudson.EnvVars;
import hudson.Extension;
import hudson.Util;
import hudson.model.Describable;
import hudson.model.Descriptor;
import hudson.model.Descriptor.FormException;
import hudson.model.Label;
import hudson.model.Node.Mode;
import hudson.model.TaskListener;
import hudson.model.labels.LabelAtom;
import hudson.plugins.sshslaves.SSHLauncher;
import hudson.slaves.Cloud;
import hudson.slaves.CommandLauncher;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.NodeProperty;
import hudson.slaves.NodePropertyDescriptor;
import hudson.slaves.RetentionStrategy;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.slaves.JnlpSlaveAgentProtocol;
import org.jenkinsci.plugins.vsphere.builders.Messages;
import org.jenkinsci.plugins.vsphere.builders.ReconfigureCpu;
import org.jenkinsci.plugins.vsphere.builders.ReconfigureMemory;
import org.jenkinsci.plugins.vsphere.builders.ReconfigureStep;
import org.jenkinsci.plugins.vsphere.folder.FolderVSphereCloudProperty;
import org.jenkinsci.plugins.vsphere.tools.HostLimits;
import org.jenkinsci.plugins.vsphere.tools.HostSelectionOptions;
import org.jenkinsci.plugins.vsphere.tools.HostWeights;
import org.jenkinsci.plugins.vsphere.tools.VSphere;
import org.jenkinsci.plugins.vsphere.tools.VSphereDuplicateException;
import org.jenkinsci.plugins.vsphere.tools.VSphereException;
import org.jenkinsci.plugins.vsphere.tools.VSphereHostSelection;
import org.jenkinsci.plugins.vsphere.tools.VSphereLogger;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 *
 * @author ksmith
 */
public class vSphereCloudSlaveTemplate implements Describable<vSphereCloudSlaveTemplate> {
    private static final Logger LOGGER = Logger.getLogger(vSphereCloudSlaveTemplate.class.getName());
    private static final String VSPHERE_ATTR_FOR_JENKINSURL =
            vSphereCloudSlaveTemplate.class.getSimpleName() + ".jenkinsUrl";

    protected static final SchemeRequirement HTTP_SCHEME = new SchemeRequirement("http");
    protected static final SchemeRequirement HTTPS_SCHEME = new SchemeRequirement("https");

    private int configVersion;
    private static final int CURRENT_CONFIG_VERSION = 1;
    private static final int DEFAULT_RECONFIGURE_START_TIMEOUT_SECONDS = 120;
    private String cloneNamePrefix; // almost final
    private final String masterImageName;
    private Boolean useSnapshot; // almost final
    private final String snapshotName;
    private final boolean linkedClone;
    private final String cluster;
    private final String resourcePool;
    private final String datastore;
    private final String folder;
    private final String customizationSpec;
    private final String templateDescription;
    private int templateInstanceCap;
    private final int numberOfExecutors;
    private final String remoteFS;
    private final String labelString;
    private final Mode mode;
    private final boolean forceVMLaunch;
    private final boolean waitForVMTools;
    private final int launchDelay;
    private final int limitedRunCount;
    private final boolean saveFailure;
    private final String targetResourcePool;
    private final String targetHost;
    private final int instancesMin;
    /** Optional; one of "", "LEAST_LOADED", "DRS_RECOMMENDED". Ignored when {@code targetHost} is set. */
    private String hostSelectionMode;
    /** Optional allow-list restricting {@code hostSelectionMode}'s candidates. */
    private Set<String> hostSelectionCandidates;

    /** Opt-in: skip candidate hosts with fewer physical cores than the VM has vCPUs. */
    private Boolean hostSelectionRequireCores;
    /** Opt-in: skip candidate hosts with less physical RAM than the VM is configured with. */
    private Boolean hostSelectionRequireMemory;
    /** Opt-in: skip candidate hosts that do not have the VM's memory size free right now. */
    private Boolean hostSelectionRequireAvailableMemory;
    /** Opt-in: with no folder given, put the clone in its source's folder rewritten for the clone's host. */
    private Boolean hostSelectionFolderFollowsHost;
    /**
     * Optional host weights for this call, same meaning as on the vSphere Cloud but as text (variables
     * allowed in build steps). If any of the four is set, they replace the cloud's weights as a whole
     * (blank ones count as 0); if none is, the cloud's apply.
     */
    private String hostWeightFreeCpuMhz;

    private String hostWeightFreeCpuPercent;
    private String hostWeightFreeMemoryMB;
    private String hostWeightFreeMemoryPercent;
    /**
     * Optional: how many seconds to wait for a host within the cloud's free resource limits to become
     * available before failing; 0 for not at all, -1 or "infinite" for as long as it takes. Blank
     * inherits the cloud's setting.
     */
    private String hostSelectionWaitSeconds;

    private String hostSelectionScoreDeviation;
    /**
     * Optional free resource limits for this call, same meaning as on the vSphere Cloud but as text. If
     * any of the four is set, they replace the cloud's limits as a whole (blank ones count as 0); if none
     * is, the cloud's apply.
     */
    private String hostMinFreeCpuMhz;

    private String hostMinFreeCpuPercent;
    private String hostMinFreeMemoryMB;
    private String hostMinFreeMemoryPercent;
    /**
     * Credentials from old configuration format. Credentials are now in the
     * {@link #launcher} configuration
     */
    @Deprecated()
    private final transient String credentialsId;

    private final List<? extends NodeProperty<?>> nodeProperties;
    private final List<? extends VSphereGuestInfoProperty> guestInfoProperties;
    private ComputerLauncher launcher;
    private RetentionStrategy<?> retentionStrategy;
    private final List<ReconfigureStep> reconfigureSteps;
    /**
     * How long (in seconds) to wait for vCenter's own power-on task to report completion when
     * starting a clone back up after applying {@link #reconfigureSteps} to it. This is a wait for
     * the vSphere-level power-on operation itself, e.g. for DRS to decide where in the cluster
     * to place the newly created VM instance, not for the guest OS/agent to become reachable
     * (that's {@link #launchDelay}/waitForVMTools, handled separately once the agent's launcher
     * runs). Defaults to the same value this was hard-coded to before it became configurable.
     */
    private int reconfigureStartTimeoutSeconds = DEFAULT_RECONFIGURE_START_TIMEOUT_SECONDS;

    private transient Set<LabelAtom> labelSet;
    protected transient vSphereCloud parent;

    @DataBoundConstructor
    public vSphereCloudSlaveTemplate(
            final String cloneNamePrefix,
            final String masterImageName,
            final Boolean useSnapshot,
            final String snapshotName,
            final boolean linkedClone,
            final String cluster,
            final String resourcePool,
            final String datastore,
            final String folder,
            final String customizationSpec,
            final String templateDescription,
            final int templateInstanceCap,
            final int numberOfExecutors,
            final String remoteFS,
            final String labelString,
            final Mode mode,
            final boolean forceVMLaunch,
            final boolean waitForVMTools,
            final int launchDelay,
            final int limitedRunCount,
            final boolean saveFailure,
            final String targetResourcePool,
            final String targetHost,
            final int instancesMin,
            final String credentialsId /*deprecated*/,
            final ComputerLauncher launcher,
            final RetentionStrategy<?> retentionStrategy,
            final List<? extends NodeProperty<?>> nodeProperties,
            final List<? extends VSphereGuestInfoProperty> guestInfoProperties,
            final List<ReconfigureStep> reconfigureSteps) {
        this.configVersion = CURRENT_CONFIG_VERSION;
        this.cloneNamePrefix = cloneNamePrefix;
        this.masterImageName = masterImageName;
        this.snapshotName = snapshotName;
        this.useSnapshot = useSnapshot;
        this.linkedClone = linkedClone;
        this.cluster = cluster;
        this.resourcePool = resourcePool;
        this.datastore = datastore;
        this.folder = folder;
        this.customizationSpec = customizationSpec;
        this.templateDescription = templateDescription;
        this.templateInstanceCap = templateInstanceCap;
        this.numberOfExecutors = numberOfExecutors;
        this.remoteFS = remoteFS;
        this.labelString = labelString;
        this.mode = mode;
        this.forceVMLaunch = forceVMLaunch;
        this.waitForVMTools = waitForVMTools;
        this.launchDelay = launchDelay;
        this.limitedRunCount = limitedRunCount;
        this.saveFailure = saveFailure;
        this.targetResourcePool = targetResourcePool;
        this.targetHost = targetHost;
        this.instancesMin = instancesMin;
        this.credentialsId = credentialsId;
        this.nodeProperties = Util.fixNull(nodeProperties);
        this.guestInfoProperties = Util.fixNull(guestInfoProperties);
        this.launcher = launcher;
        this.retentionStrategy = retentionStrategy;
        this.reconfigureSteps = Util.fixNull(reconfigureSteps);
        readResolve();
    }

    public String getCloneNamePrefix() {
        return this.cloneNamePrefix;
    }

    public String getMasterImageName() {
        return this.masterImageName;
    }

    public boolean getUseSnapshot() {
        return useSnapshot.booleanValue();
    }

    public String getSnapshotName() {
        return this.snapshotName;
    }

    public boolean getLinkedClone() {
        return this.linkedClone;
    }

    public String getCluster() {
        return this.cluster;
    }

    public String getResourcePool() {
        return this.resourcePool;
    }

    public String getDatastore() {
        return this.datastore;
    }

    public String getFolder() {
        return this.folder;
    }

    public String getCustomizationSpec() {
        return this.customizationSpec;
    }

    public String getTemplateDescription() {
        return this.templateDescription;
    }

    public int getTemplateInstanceCap() {
        if (this.templateInstanceCap == Integer.MAX_VALUE) {
            return 0;
        }
        return this.templateInstanceCap;
    }

    public int getNumberOfExecutors() {
        return this.numberOfExecutors;
    }

    public String getRemoteFS() {
        return this.remoteFS;
    }

    public String getLabelString() {
        return this.labelString;
    }

    public Mode getMode() {
        return this.mode;
    }

    public boolean getForceVMLaunch() {
        return this.forceVMLaunch;
    }

    public boolean getWaitForVMTools() {
        return this.waitForVMTools;
    }

    public int getLaunchDelay() {
        return this.launchDelay;
    }

    public int getLimitedRunCount() {
        return this.limitedRunCount;
    }

    public int getInstancesMin() {
        return this.instancesMin;
    }

    public boolean getSaveFailure() {
        return this.saveFailure;
    }

    public String getTargetResourcePool() {
        return this.targetResourcePool;
    }

    public String getTargetHost() {
        return this.targetHost;
    }

    public String getHostSelectionMode() {
        return this.hostSelectionMode;
    }

    @DataBoundSetter
    public void setHostSelectionMode(String hostSelectionMode) {
        this.hostSelectionMode = hostSelectionMode;
    }

    /** @see #reconfigureStartTimeoutSeconds */
    public int getReconfigureStartTimeoutSeconds() {
        return this.reconfigureStartTimeoutSeconds;
    }

    @DataBoundSetter
    public void setReconfigureStartTimeoutSeconds(int reconfigureStartTimeoutSeconds) {
        this.reconfigureStartTimeoutSeconds = reconfigureStartTimeoutSeconds;
    }

    /** Canonical form, for pipeline/API/JCasC consumers. */
    public Set<String> getHostSelectionCandidates() {
        return this.hostSelectionCandidates;
    }

    /**
     * Takes a flat list of individual host names - the natural shape for a pipeline or
     * JCasC YAML caller that already has one. See {@link #setHostSelectionCandidatesAsString}
     * for the comma-separated-string equivalent (used by the classic UI textbox). Both
     * are kept as separate, concretely-typed properties rather than one that accepts
     * either shape: Jenkins' JCasC introspection resolves exactly one configurator per
     * property type, so a single {@code Object}-typed (or overloaded) setter is not
     * reliably usable from YAML, even though pipeline's looser binding tolerates it.
     */
    @DataBoundSetter
    public void setHostSelectionCandidates(Collection<String> hostSelectionCandidates) {
        this.hostSelectionCandidates =
                hostSelectionCandidates == null ? null : new LinkedHashSet<>(hostSelectionCandidates);
    }

    /**
     * For the classic config UI textbox, and pipeline/JCasC callers that prefer a plain
     * string. Blank means "inherit the cloud's default candidate list" (see {@link
     * vSphereCloud#getHostSelectionCandidates()}); a single comma explicitly overrides
     * to "no restriction at this call site" - see {@link VSphereHostSelection#toAllowListString}.
     */
    public String getHostSelectionCandidatesAsString() {
        return VSphereHostSelection.toAllowListString(this.hostSelectionCandidates);
    }

    @DataBoundSetter
    public void setHostSelectionCandidatesAsString(String hostSelectionCandidatesCsv) {
        this.hostSelectionCandidates = VSphereHostSelection.parseAllowListOrNull(hostSelectionCandidatesCsv);
    }

    /**
     * Opt-in override of the cloud's default: only consider hosts with at least as many
     * physical CPU cores as the VM has vCPUs. {@code null} (the default) inherits the cloud's
     * setting; {@code true}/{@code false} override it for this call site.
     */
    public Boolean getHostSelectionRequireCores() {
        return hostSelectionRequireCores;
    }

    @DataBoundSetter
    public void setHostSelectionRequireCores(Boolean hostSelectionRequireCores) {
        this.hostSelectionRequireCores = hostSelectionRequireCores;
    }

    /**
     * For the classic config UI, where an unset ("inherit") value has to survive a round trip as
     * an empty string; pipeline and JCasC callers should use {@link #getHostSelectionRequireCores}.
     */
    public String getHostSelectionRequireCoresAsString() {
        return HostSelectionOptions.triStateToString(hostSelectionRequireCores);
    }

    @DataBoundSetter
    public void setHostSelectionRequireCoresAsString(String hostSelectionRequireCoresAsString) {
        this.hostSelectionRequireCores = HostSelectionOptions.triStateFromString(hostSelectionRequireCoresAsString);
    }

    /**
     * Opt-in override of the cloud's default: only consider hosts with at least as much
     * physical RAM as the VM is configured with. {@code null} (the default) inherits the
     * cloud's setting; {@code true}/{@code false} override it for this call site.
     */
    public Boolean getHostSelectionRequireMemory() {
        return hostSelectionRequireMemory;
    }

    @DataBoundSetter
    public void setHostSelectionRequireMemory(Boolean hostSelectionRequireMemory) {
        this.hostSelectionRequireMemory = hostSelectionRequireMemory;
    }

    /**
     * For the classic config UI, where an unset ("inherit") value has to survive a round trip as
     * an empty string; pipeline and JCasC callers should use {@link #getHostSelectionRequireMemory}.
     */
    public String getHostSelectionRequireMemoryAsString() {
        return HostSelectionOptions.triStateToString(hostSelectionRequireMemory);
    }

    @DataBoundSetter
    public void setHostSelectionRequireMemoryAsString(String hostSelectionRequireMemoryAsString) {
        this.hostSelectionRequireMemory = HostSelectionOptions.triStateFromString(hostSelectionRequireMemoryAsString);
    }

    /**
     * Opt-in override of the cloud's default: only consider hosts that currently have at least as
     * much memory free as the VM is configured with, so it is not swapped by the hypervisor.
     * {@code null} (the default) inherits the cloud's setting; {@code true}/{@code false} override
     * it for this call site.
     */
    public Boolean getHostSelectionRequireAvailableMemory() {
        return hostSelectionRequireAvailableMemory;
    }

    @DataBoundSetter
    public void setHostSelectionRequireAvailableMemory(Boolean hostSelectionRequireAvailableMemory) {
        this.hostSelectionRequireAvailableMemory = hostSelectionRequireAvailableMemory;
    }

    /**
     * For the classic config UI, where an unset ("inherit") value has to survive a round trip as
     * an empty string; pipeline and JCasC callers should use {@link #getHostSelectionRequireAvailableMemory}.
     */
    public String getHostSelectionRequireAvailableMemoryAsString() {
        return HostSelectionOptions.triStateToString(hostSelectionRequireAvailableMemory);
    }

    @DataBoundSetter
    public void setHostSelectionRequireAvailableMemoryAsString(String hostSelectionRequireAvailableMemoryAsString) {
        this.hostSelectionRequireAvailableMemory =
                HostSelectionOptions.triStateFromString(hostSelectionRequireAvailableMemoryAsString);
    }

    /**
     * Opt-in override of the cloud's default: if no folder is given, put the clone in the folder of its source
     * with the source's host name replaced by the name of the host the clone is placed on, if such a folder
     * exists. {@code null} (the default) inherits the cloud's setting.
     */
    public Boolean getHostSelectionFolderFollowsHost() {
        return hostSelectionFolderFollowsHost;
    }

    @DataBoundSetter
    public void setHostSelectionFolderFollowsHost(Boolean hostSelectionFolderFollowsHost) {
        this.hostSelectionFolderFollowsHost = hostSelectionFolderFollowsHost;
    }

    /**
     * For the classic config UI, where an unset ("inherit") value has to survive a round trip as
     * an empty string; pipeline and JCasC callers should use {@link #getHostSelectionFolderFollowsHost}.
     */
    public String getHostSelectionFolderFollowsHostAsString() {
        return HostSelectionOptions.triStateToString(hostSelectionFolderFollowsHost);
    }

    @DataBoundSetter
    public void setHostSelectionFolderFollowsHostAsString(String value) {
        this.hostSelectionFolderFollowsHost = HostSelectionOptions.triStateFromString(value);
    }

    public String getHostMinFreeCpuMhz() {
        return hostMinFreeCpuMhz;
    }

    @DataBoundSetter
    public void setHostMinFreeCpuMhz(String hostMinFreeCpuMhz) {
        this.hostMinFreeCpuMhz = hostMinFreeCpuMhz;
    }

    public String getHostMinFreeCpuPercent() {
        return hostMinFreeCpuPercent;
    }

    @DataBoundSetter
    public void setHostMinFreeCpuPercent(String hostMinFreeCpuPercent) {
        this.hostMinFreeCpuPercent = hostMinFreeCpuPercent;
    }

    public String getHostMinFreeMemoryMB() {
        return hostMinFreeMemoryMB;
    }

    @DataBoundSetter
    public void setHostMinFreeMemoryMB(String hostMinFreeMemoryMB) {
        this.hostMinFreeMemoryMB = hostMinFreeMemoryMB;
    }

    public String getHostMinFreeMemoryPercent() {
        return hostMinFreeMemoryPercent;
    }

    @DataBoundSetter
    public void setHostMinFreeMemoryPercent(String hostMinFreeMemoryPercent) {
        this.hostMinFreeMemoryPercent = hostMinFreeMemoryPercent;
    }

    public String getHostSelectionScoreDeviation() {
        return hostSelectionScoreDeviation;
    }

    /** Overrides the cloud's score deviation (0..1, negative: top host only, above 1: any host); blank inherits it. */
    @DataBoundSetter
    public void setHostSelectionScoreDeviation(String hostSelectionScoreDeviation) {
        this.hostSelectionScoreDeviation = hostSelectionScoreDeviation;
    }

    public String getHostSelectionWaitSeconds() {
        return hostSelectionWaitSeconds;
    }

    @DataBoundSetter
    public void setHostSelectionWaitSeconds(String hostSelectionWaitSeconds) {
        this.hostSelectionWaitSeconds = hostSelectionWaitSeconds;
    }

    public String getHostWeightFreeCpuMhz() {
        return hostWeightFreeCpuMhz;
    }

    @DataBoundSetter
    public void setHostWeightFreeCpuMhz(String hostWeightFreeCpuMhz) {
        this.hostWeightFreeCpuMhz = hostWeightFreeCpuMhz;
    }

    public String getHostWeightFreeCpuPercent() {
        return hostWeightFreeCpuPercent;
    }

    @DataBoundSetter
    public void setHostWeightFreeCpuPercent(String hostWeightFreeCpuPercent) {
        this.hostWeightFreeCpuPercent = hostWeightFreeCpuPercent;
    }

    public String getHostWeightFreeMemoryMB() {
        return hostWeightFreeMemoryMB;
    }

    @DataBoundSetter
    public void setHostWeightFreeMemoryMB(String hostWeightFreeMemoryMB) {
        this.hostWeightFreeMemoryMB = hostWeightFreeMemoryMB;
    }

    public String getHostWeightFreeMemoryPercent() {
        return hostWeightFreeMemoryPercent;
    }

    @DataBoundSetter
    public void setHostWeightFreeMemoryPercent(String hostWeightFreeMemoryPercent) {
        this.hostWeightFreeMemoryPercent = hostWeightFreeMemoryPercent;
    }

    /**
     * Gets the old (deprecated) credentialsId field.
     *
     * @return the old, deprecated, credentialsId field.
     * @deprecated credentials are now in the {@link #getLauncher()} property.
     */
    @Deprecated()
    public String getCredentialsId() {
        return this.credentialsId;
    }

    public List<? extends NodeProperty<?>> getNodeProperties() {
        return this.nodeProperties;
    }

    public List<? extends VSphereGuestInfoProperty> getGuestInfoProperties() {
        return this.guestInfoProperties;
    }

    public Set<LabelAtom> getLabelSet() {
        return this.labelSet;
    }

    public vSphereCloud getParent() {
        return this.parent;
    }

    public ComputerLauncher getLauncher() {
        return this.launcher;
    }

    public RetentionStrategy<?> getRetentionStrategy() {
        return this.retentionStrategy;
    }

    public List<ReconfigureStep> getReconfigureSteps() {
        return this.reconfigureSteps;
    }

    protected Object readResolve() {
        this.labelSet = Label.parse(labelString);
        if (this.templateInstanceCap == 0) {
            this.templateInstanceCap = Integer.MAX_VALUE;
        }
        if (this.reconfigureStartTimeoutSeconds <= 0) {
            // Either loaded from before this field existed (XStream doesn't run field
            // initializers), or someone set 0/negative, which would make startVm() return
            // instantly without ever confirming power-on succeeded -- not a useful value either way.
            this.reconfigureStartTimeoutSeconds = DEFAULT_RECONFIGURE_START_TIMEOUT_SECONDS;
        }
        if (this.useSnapshot == null) {
            this.useSnapshot = Boolean.valueOf(this.snapshotName != null);
        }
        /*
         * If we've upgraded from an earlier version of the plugin
         * where things were hard-coded instead of configurable
         * then we'll need to transfer the data across to the new
         * format.
         */
        if (this.launcher == null) {
            LOGGER.log(Level.CONFIG, "{0} loaded old configuration that had hard-coded SSHLauncher.", this);
            try {
                final String oldCredentialsIdOrNull = getCredentialsId();
                final String oldCredentialsId = oldCredentialsIdOrNull == null ? "" : oldCredentialsIdOrNull;
                // these were the old hard-coded settings
                this.launcher =
                        new SSHLauncher("", 0, oldCredentialsId, null, null, null, null, this.launchDelay, 3, 60, null);
                LOGGER.log(Level.CONFIG, " - now configured to use {0}(..., {1}, ...)", new Object[] {
                    this.launcher.getClass().getSimpleName(), oldCredentialsId
                });
            } catch (Exception ex) {
                LOGGER.log(Level.CONFIG, " - Failed to reconfigure launcher", ex);
            }
        }
        if (this.retentionStrategy == null) {
            LOGGER.log(
                    Level.CONFIG,
                    "{0} loaded old configuration that had hard-coded RunOnceCloudRetentionStrategy.",
                    this);
            try {
                // these were the old hard-coded settings
                final int oldTimeout = 2;
                this.retentionStrategy = new RunOnceCloudRetentionStrategy(oldTimeout);
                LOGGER.log(Level.CONFIG, " - now configured to use {0}({1})", new Object[] {
                    this.retentionStrategy.getClass().getSimpleName(), oldTimeout
                });
            } catch (Exception ex) {
                LOGGER.log(Level.CONFIG, " - Failed to reconfigure strategy", ex);
            }
        }
        // Earlier versions of the code may have stored configuration in a
        // different way but in the same kind of fields, so we need an explicit
        // versioning to know how to mutate the data.
        if (configVersion <= 0) {
            LOGGER.log(
                    Level.CONFIG,
                    "{0} loaded old configuration that had hard-coded underscore at the end of the cloneNamePrefix.",
                    this);
            // In version one, the underscore was removed from the code so we
            // have to put it in the data (the user is then free to change it to
            // something else if they want to).
            this.cloneNamePrefix = this.cloneNamePrefix + "_";
            configVersion = 1;
        }
        // Note: Subsequent changes dependent on configVersion should go above
        // this line.
        if (configVersion < CURRENT_CONFIG_VERSION) {
            throw new IllegalStateException(
                    "Internal error: configVersion==" + configVersion
                            + " at end of readResolve method, but the current config version should be "
                            + CURRENT_CONFIG_VERSION
                            + ".  Either CURRENT_CONFIG_VERSION is incorrect or the readResolve method is not setting configVersion when it upgrades the data.");
        }
        if (configVersion > CURRENT_CONFIG_VERSION) {
            LOGGER.log(
                    Level.WARNING,
                    "{0} was defined by a later version of the plugin "
                            + "(one that saved with configVersion={1}, whereas this version of the plugin is expecting {2}).  "
                            + "The code may not function as expected.",
                    new Object[] {this, configVersion, CURRENT_CONFIG_VERSION});
        }
        return this;
    }

    public vSphereCloudProvisionedSlave provision(final String cloneName, final TaskListener listener)
            throws VSphereException, FormException, IOException, InterruptedException {
        final Map<String, String> resolvedExtraConfigParameters = calculateExtraConfigParameters(cloneName, listener);
        final VSphere vSphere = getParent().vSphereInstance();
        final vSphereCloudProvisionedSlave slave;
        try {
            slave = provision(cloneName, listener, resolvedExtraConfigParameters, vSphere);
        } finally {
            vSphere.disconnect();
        }
        return slave;
    }

    /**
     * The vCPU count that {@link #reconfigureSteps} will set on a clone, or null if none of them
     * sets one or its value cannot be worked out ahead of time (e.g. it uses a variable that only
     * exists at build time) - in which case the master image's size is assumed.
     */
    @CheckForNull
    Integer reconfiguredCpuCores() {
        Integer result = null;
        for (ReconfigureStep step : Util.fixNull(reconfigureSteps)) {
            if (step instanceof ReconfigureCpu) {
                result = parsePositive(((ReconfigureCpu) step).getCpuCores());
            }
        }
        return result;
    }

    /** The memory size (MB) that {@link #reconfigureSteps} will set on a clone; see {@link #reconfiguredCpuCores()}. */
    @CheckForNull
    Long reconfiguredMemoryMB() {
        Long result = null;
        for (ReconfigureStep step : Util.fixNull(reconfigureSteps)) {
            if (step instanceof ReconfigureMemory) {
                Integer parsed = parsePositive(((ReconfigureMemory) step).getMemorySize());
                result = parsed == null ? null : Long.valueOf(parsed);
            }
        }
        return result;
    }

    private static @CheckForNull Integer parsePositive(@CheckForNull String value) {
        if (value == null) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(new EnvVars().expand(value).trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * What host selection should do for a clone of this template: the cloud's defaults overridden by
     * this template's own settings (including its own host weights, which replace the cloud's as a
     * whole), told that the clone is resized by this template's reconfigure steps right after it is
     * created.
     */
    HostSelectionOptions buildHostSelectionOptions(@CheckForNull vSphereCloud cloud) throws VSphereException {
        final HostWeights weightsOverride = HostWeights.parseOverride(
                hostWeightFreeCpuMhz, hostWeightFreeCpuPercent, hostWeightFreeMemoryMB, hostWeightFreeMemoryPercent);
        return vSphereCloud
                .hostSelectionOptions(
                        cloud,
                        hostSelectionRequireCores,
                        hostSelectionRequireMemory,
                        hostSelectionRequireAvailableMemory,
                        weightsOverride,
                        HostSelectionOptions.parseWaitSeconds(hostSelectionWaitSeconds),
                        HostLimits.parseOverride(
                                hostMinFreeCpuMhz,
                                hostMinFreeCpuPercent,
                                hostMinFreeMemoryMB,
                                hostMinFreeMemoryPercent),
                        hostSelectionFolderFollowsHost)
                .withScoreDeviationOverride(HostSelectionOptions.parseScoreDeviation(hostSelectionScoreDeviation))
                .withVmSize(reconfiguredCpuCores(), reconfiguredMemoryMB());
    }

    private vSphereCloudProvisionedSlave provision(
            final String cloneName,
            final TaskListener listener,
            final Map<String, String> resolvedExtraConfigParameters,
            final VSphere vSphere)
            throws VSphereException, FormException, IOException {
        final PrintStream logger = listener.getLogger();
        final boolean useCurrentSnapshot;
        final String snapshotToUse;
        if (getUseSnapshot()) {
            final String sn = getSnapshotName();
            if (sn != null && !sn.isEmpty()) {
                useCurrentSnapshot = false;
                snapshotToUse = sn;
            } else {
                useCurrentSnapshot = true;
                snapshotToUse = null;
            }
        } else {
            useCurrentSnapshot = false;
            snapshotToUse = null;
        }
        final vSphereCloud sourceCloud = getParent();
        final String cloudDefaultHostSelectionMode = sourceCloud != null ? sourceCloud.getHostSelectionMode() : null;
        final Set<String> cloudDefaultHostSelectionCandidates =
                sourceCloud != null ? sourceCloud.getHostSelectionCandidates() : null;
        final String resolvedHostSelectionMode =
                VSphereHostSelection.resolveMode(cloudDefaultHostSelectionMode, this.hostSelectionMode);
        final Set<String> resolvedHostSelectionCandidates = VSphereHostSelection.resolveCandidates(
                cloudDefaultHostSelectionCandidates, this.hostSelectionCandidates);
        final HostSelectionOptions hostSelectionOptions = buildHostSelectionOptions(sourceCloud);
        try {
            final boolean willReconfigure = reconfigureSteps != null && !reconfigureSteps.isEmpty();
            vSphere.cloneOrDeployVm(
                    cloneName,
                    this.masterImageName,
                    this.linkedClone,
                    this.resourcePool,
                    this.cluster,
                    this.datastore,
                    this.folder,
                    useCurrentSnapshot,
                    snapshotToUse,
                    !willReconfigure,
                    resolvedExtraConfigParameters,
                    this.customizationSpec,
                    this.targetHost,
                    resolvedHostSelectionMode,
                    resolvedHostSelectionCandidates,
                    hostSelectionOptions,
                    logger);
            LOGGER.log(Level.FINE, "Created new VM {0} from image {1}", new Object[] {cloneName, this.masterImageName});
            if (willReconfigure) {
                final VirtualMachine vm = vSphere.getVmByName(cloneName);
                final EnvVars env = new EnvVars();
                final List<ReconfigureStep> actionSteps = new ArrayList<>();
                for (ReconfigureStep globalStep : reconfigureSteps) {
                    // Do not mutate global steps to perform reconfiguration - use a clone
                    actionSteps.add((ReconfigureStep) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(globalStep)));
                }
                try {
                    ReconfigureStep.reconfigureVm(
                            vSphere,
                            vm,
                            actionSteps,
                            actionStep -> actionStep.perform(env, listener),
                            spec -> vSphere.reconfigureVm(cloneName, spec),
                            logger);
                } catch (IOException | InterruptedException e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    throw new VSphereException(e);
                }
                vSphere.startVm(cloneName, reconfigureStartTimeoutSeconds);
            }
        } catch (VSphereDuplicateException ex) {
            final String vmJenkinsUrl = findWhichJenkinsThisVMBelongsTo(vSphere, cloneName);
            if (vmJenkinsUrl == null) {
                LOGGER.log(
                        Level.SEVERE,
                        "VM {0} name clashes with one we wanted to use, but it wasn't started by this plugin.",
                        cloneName);
                throw ex;
            }
            final String ourJenkinsUrl = Jenkins.getInstance().getRootUrl();
            if (vmJenkinsUrl.equals(ourJenkinsUrl)) {
                LOGGER.log(
                        Level.INFO,
                        "Found existing VM {0} that we started previously (and must have either lost track of it or failed to delete it).",
                        cloneName);
            } else {
                LOGGER.log(
                        Level.SEVERE,
                        "VM {0} name clashes with one we wanted to use, but it doesn't belong to this Jenkins server: it belongs to {1}.  You MUST reconfigure one of these Jenkins servers to use a different naming strategy so that we no longer get clashes within vSphere host {2}. i.e. change the cloneNamePrefix on one/both to ensure uniqueness.",
                        new Object[] {cloneName, vmJenkinsUrl, this.getParent().getVsHost()});
                throw ex;
            }
        } catch (VSphereException ex) {
            // if anything else went wrong, attempt to tidy up
            try {
                vSphere.destroyVm(cloneName, false);
            } catch (Exception logOnly) {
                LOGGER.log(
                        Level.SEVERE,
                        "Unable to create and power-on new VM " + VSphereLogger.quoted(cloneName)
                                + " (cloned from image "
                                + this.masterImageName
                                + ") and, worse, bits of the VM may still exist as the attempt to delete the remains also failed.",
                        logOnly);
            }
            throw ex;
        }
        vSphereCloudProvisionedSlave slave = null;
        try {
            final ComputerLauncher configuredLauncher = determineLauncher(vSphere, cloneName);
            final RetentionStrategy<?> configuredStrategy = determineRetention();
            final String snapshotNameForLauncher =
                    ""; /* we don't make the launcher do anything with snapshots because our clone won't be created with any */
            slave = new vSphereCloudProvisionedSlave(
                    cloneName,
                    getTemplateDescription(),
                    getRemoteFS(),
                    String.valueOf(getNumberOfExecutors()),
                    getMode(),
                    getLabelString(),
                    configuredLauncher,
                    configuredStrategy,
                    makeCopyOfList(getNodeProperties()),
                    getParent().getVsDescription(),
                    cloneName,
                    getForceVMLaunch(),
                    getWaitForVMTools(),
                    snapshotNameForLauncher,
                    String.valueOf(getLaunchDelay()),
                    null,
                    String.valueOf(getLimitedRunCount()));
        } finally {
            // if anything went wrong, try to tidy up
            if (slave == null) {
                LOGGER.log(Level.FINER, "Creation of slave failed after cloning VM: destroying clone {0}", cloneName);
                vSphere.destroyVm(cloneName, false);
            }
        }
        return slave;
    }

    private <T> List<T> makeCopyOfList(List<? extends T> listOrNull) {
        final List<? extends T> originalList = Util.fixNull(listOrNull);
        final List<T> copyList = new ArrayList<T>(originalList.size());
        for (final T originalElement : originalList) {
            final T copyOfElement = makeCopy(originalElement);
            copyList.add(copyOfElement);
        }
        return copyList;
    }

    @SuppressWarnings("unchecked")
    private static <T> T makeCopy(final T original) {
        final String xml = Jenkins.XSTREAM.toXML(original);
        final Object copy = Jenkins.XSTREAM.fromXML(xml);
        return (T) copy;
    }

    private ComputerLauncher determineLauncher(final VSphere vSphere, final String cloneName) throws VSphereException {
        if (launcher instanceof JNLPLauncher) {
            return launcher;
        }
        if (launcher instanceof CommandLauncher) {
            return launcher;
        }
        if (launcher instanceof SSHLauncher) {
            final SSHLauncher sshLauncher = (SSHLauncher) launcher;
            LOGGER.log(Level.FINER, "Slave {0} uses SSHLauncher - obtaining IP address...", cloneName);
            final String ip = vSphere.getIp(vSphere.getVmByName(cloneName), 1000);
            LOGGER.log(Level.FINER, "Slave {0} has IP address {1}", new Object[] {cloneName, ip});
            final SSHLauncher launcherWithIPAddress = new SSHLauncher(
                    ip,
                    sshLauncher.getPort(),
                    sshLauncher.getCredentialsId(),
                    sshLauncher.getJvmOptions(),
                    sshLauncher.getJavaPath(),
                    sshLauncher.getPrefixStartSlaveCmd(),
                    sshLauncher.getSuffixStartSlaveCmd(),
                    sshLauncher.getLaunchTimeoutSeconds(),
                    sshLauncher.getMaxNumRetries(),
                    sshLauncher.getRetryWaitTime(),
                    sshLauncher.getSshHostKeyVerificationStrategy());
            return launcherWithIPAddress;
        }
        throw new IllegalStateException("Unsupported launcher (" + launcher + ") in template configuration");
    }

    private RetentionStrategy<?> determineRetention() {
        if (retentionStrategy instanceof RunOnceCloudRetentionStrategy) {
            final RunOnceCloudRetentionStrategy templateStrategy = (RunOnceCloudRetentionStrategy) retentionStrategy;
            final RunOnceCloudRetentionStrategy cloneStrategy =
                    new RunOnceCloudRetentionStrategy(templateStrategy.getIdleMinutes());
            return cloneStrategy;
        }
        if (retentionStrategy instanceof VSphereCloudRetentionStrategy) {
            final VSphereCloudRetentionStrategy templateStrategy = (VSphereCloudRetentionStrategy) retentionStrategy;
            final VSphereCloudRetentionStrategy cloneStrategy =
                    new VSphereCloudRetentionStrategy(templateStrategy.getIdleMinutes());
            cloneStrategy.setLifespanMinutes(templateStrategy.getLifespanMinutes());
            return cloneStrategy;
        }
        throw new IllegalStateException(
                "Unsupported retentionStrategy (" + retentionStrategy + ") in template configuration");
    }

    @SuppressWarnings("unchecked")
    @Override
    public Descriptor<vSphereCloudSlaveTemplate> getDescriptor() {
        return Jenkins.getInstance().getDescriptor(getClass());
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<vSphereCloudSlaveTemplate> {
        @Override
        public String getDisplayName() {
            return "";
        }

        public FormValidation doCheckCloneNamePrefix(@QueryParameter String cloneNamePrefix) {
            return FormValidation.validateRequired(cloneNamePrefix);
        }

        public FormValidation doCheckLimitedRunCount(@QueryParameter String limitedRunCount) {
            return FormValidation.validateNonNegativeInteger(limitedRunCount);
        }

        public FormValidation doCheckInstancesMin(@QueryParameter String instancesMin) {
            return FormValidation.validateNonNegativeInteger(instancesMin);
        }

        public FormValidation doCheckTemplateInstanceCap(@QueryParameter String templateInstanceCap) {
            return FormValidation.validateNonNegativeInteger(templateInstanceCap);
        }

        public FormValidation doCheckNumberOfExecutors(@QueryParameter String numberOfExecutors) {
            return FormValidation.validatePositiveInteger(numberOfExecutors);
        }

        public FormValidation doCheckLinkedClone(
                @QueryParameter boolean linkedClone, @QueryParameter boolean useSnapshot) {
            final boolean noSnapshot = !useSnapshot;
            if (linkedClone && noSnapshot) {
                return FormValidation.warning("Linked clones are based upon a snapshot.");
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckLaunchDelay(@QueryParameter String launchDelay) {
            return FormValidation.validateNonNegativeInteger(launchDelay);
        }

        public ListBoxModel doFillHostSelectionModeItems() {
            // all of them: the form hides those that the type of connection of the cloud has no use for
            return VSphereHostSelection.modeItems("(none - inherit the cloud's default)", true, null);
        }

        @RequirePOST
        public ListBoxModel doFillHostSelectionRequireCoresAsStringItems(
                @AncestorInPath AbstractFolder<?> containingFolderOrNull) {
            throwUnlessUserHasPermissionToConfigureCloud(containingFolderOrNull);
            return HostSelectionOptions.triStateItems();
        }

        @RequirePOST
        public ListBoxModel doFillHostSelectionRequireMemoryAsStringItems(
                @AncestorInPath AbstractFolder<?> containingFolderOrNull) {
            throwUnlessUserHasPermissionToConfigureCloud(containingFolderOrNull);
            return HostSelectionOptions.triStateItems();
        }

        @RequirePOST
        public ListBoxModel doFillHostSelectionRequireAvailableMemoryAsStringItems(
                @AncestorInPath AbstractFolder<?> containingFolderOrNull) {
            throwUnlessUserHasPermissionToConfigureCloud(containingFolderOrNull);
            return HostSelectionOptions.triStateItems();
        }

        @RequirePOST
        public ListBoxModel doFillHostSelectionFolderFollowsHostAsStringItems(
                @AncestorInPath AbstractFolder<?> containingFolderOrNull) {
            throwUnlessUserHasPermissionToConfigureCloud(containingFolderOrNull);
            return HostSelectionOptions.triStateItems();
        }

        /**
         * The cloud with this description, as it was saved (in the folder whose configuration this is, or in Jenkins),
         * or null if there is none.
         */
        private static @CheckForNull vSphereCloud savedCloud(
                @CheckForNull AbstractFolder<?> containingFolderOrNull, @CheckForNull String vsDescription) {
            if (vsDescription == null) {
                return null;
            }
            final List<vSphereCloud> clouds = new ArrayList<>();
            if (containingFolderOrNull == null) {
                for (Cloud cloud : Jenkins.get().clouds) {
                    if (cloud instanceof vSphereCloud) {
                        clouds.add((vSphereCloud) cloud);
                    }
                }
            } else {
                final FolderVSphereCloudProperty property =
                        containingFolderOrNull.getProperties().get(FolderVSphereCloudProperty.class);
                if (property != null && property.getVsphereClouds() != null) {
                    clouds.addAll(property.getVsphereClouds());
                }
            }
            for (vSphereCloud cloud : clouds) {
                if (vsDescription.equals(cloud.getVsDescription())) {
                    return cloud;
                }
            }
            return null;
        }

        /**
         * Checks the template against the hypervisor of its cloud.
         *
         * <p>A vCenter is connected to with what the form says (its host, credentials and certificate setting). A
         * standalone ESXi host over SSH is connected to with the saved connection settings of the cloud, found by
         * its description: those are more than the form can send to this button (the other hosts, the fingerprints
         * that were trusted on their first use, which are kept with the saved settings), and the settings of both
         * connection types can be in the form, which a button cannot tell apart. The settings of an ESXi host
         * ({@code hostKeyPolicy}) in the form, with a host that is not a URL, and no saved ESXi cloud, mean that the
         * cloud is to be saved first.
         */
        @RequirePOST
        public FormValidation doTestCloneParameters(
                @AncestorInPath AbstractFolder<?> containingFolderOrNull,
                @QueryParameter String vsDescription,
                @QueryParameter String vsHost,
                @QueryParameter boolean allowUntrustedCertificate,
                @QueryParameter String credentialsId,
                @QueryParameter String hostKeyPolicy,
                @QueryParameter String masterImageName,
                @QueryParameter boolean linkedClone,
                @QueryParameter boolean useSnapshot,
                @QueryParameter String snapshotName,
                @QueryParameter String targetHost,
                @QueryParameter String hostSelectionCandidatesAsString) {
            throwUnlessUserHasPermissionToConfigureCloud(containingFolderOrNull);
            try {
                final vSphereCloud saved = savedCloud(containingFolderOrNull, Util.fixEmptyAndTrim(vsDescription));
                final VSphereConnectionConfig savedConfig = saved == null ? null : saved.getVsConnectionConfig();
                final VSphereConnectionConfig config;
                if (savedConfig != null
                        && savedConfig.getBackendType() == VSphereConnectionConfig.BackendType.ESXI_SSH) {
                    config = savedConfig;
                } else if (Util.fixEmptyAndTrim(hostKeyPolicy) != null && vsHost != null && !vsHost.contains("://")) {
                    return FormValidation.warning("The template of a standalone ESXi host is checked over SSH with"
                            + " the saved connection settings of its cloud: save the cloud first, then check it.");
                } else {
                    config = new VSphereConnectionConfig(vsHost, allowUntrustedCertificate, credentialsId);
                }
                final VSphere vsphere = VSphere.connect(config);
                try {
                    final VirtualMachine vm = vsphere.getVmByName(masterImageName);
                    if (vm == null) {
                        return FormValidation.error(
                                Messages.validation_notFound("master image \"" + masterImageName + "\""));
                    }
                    if (useSnapshot) {
                        if (snapshotName != null && !snapshotName.isEmpty()) {
                            final Object snapshot = vsphere.getSnapshotInTree(vm, snapshotName);
                            if (snapshot == null) {
                                return FormValidation.error(
                                        Messages.validation_notFound("snapshot \"" + snapshotName + "\""));
                            }
                        } else {
                            // what the clone is made from is the current snapshot, which a VM has once it has any;
                            // the snapshots are what both kinds of connection tell (an ESXi host does not tell which
                            // one is the current one the way vCenter does)
                            final VirtualMachineSnapshotInfo snapshots = vm.getSnapshot();
                            if (snapshots == null
                                    || snapshots.getRootSnapshotList() == null
                                    || snapshots.getRootSnapshotList().length == 0) {
                                return FormValidation.error("No snapshots found.");
                            }
                        }
                    } else {
                        if (linkedClone) {
                            return FormValidation.warning(
                                    "vSphere doesn't like creating linked clones without a snapshot");
                        }
                    }

                    if (targetHost != null && !targetHost.isEmpty() && !vsphere.hostExists(targetHost)) {
                        return FormValidation.error(Messages.validation_notFound("host \"" + targetHost + "\""));
                    }

                    if (hostSelectionCandidatesAsString != null && !hostSelectionCandidatesAsString.isEmpty()) {
                        for (String candidateHost :
                                VSphereHostSelection.parseAllowList(hostSelectionCandidatesAsString)) {
                            if (!vsphere.hostExists(candidateHost)) {
                                return FormValidation.error("Candidate host \"" + candidateHost + "\" was not found.");
                            }
                        }
                    }

                    return FormValidation.ok(Messages.validation_success());
                } finally {
                    vsphere.disconnect();
                }
            } catch (Exception e) {
                return FormValidation.error(e, "Problem validating");
            }
        }

        public static List<Descriptor<ComputerLauncher>> getLauncherDescriptors() {
            final List<String> supportedLaunchers = Arrays.asList(
                    SSHLauncher.class.getName(), CommandLauncher.class.getName(), JNLPLauncher.class.getName());
            final List<Descriptor<ComputerLauncher>> knownLaunchers =
                    Jenkins.getInstance().getDescriptorList(ComputerLauncher.class);
            final List<Descriptor<ComputerLauncher>> result = new ArrayList<>(knownLaunchers.size());
            for (final Descriptor<ComputerLauncher> knownLauncher : knownLaunchers) {
                if (supportedLaunchers.contains(knownLauncher.getId())) {
                    result.add(knownLauncher);
                }
            }
            return result;
        }

        public static List<Descriptor<RetentionStrategy<?>>> getRetentionStrategyDescriptors() {
            final List<Descriptor<RetentionStrategy<?>>> result = new ArrayList<>();
            result.add(RunOnceCloudRetentionStrategy.DESCRIPTOR);
            result.add(VSphereCloudRetentionStrategy.DESCRIPTOR);
            return result;
        }

        /**
         * Returns the list of {@link NodePropertyDescriptor} appropriate for the
         * {@link vSphereCloudSlave}s that are created from this template.
         *
         * @return the filtered list
         */
        @SuppressWarnings("unchecked")
        @NonNull
        @Restricted(NoExternalUse.class) // used by Jelly EL only
        public List<NodePropertyDescriptor> getNodePropertiesDescriptors() {
            List<NodePropertyDescriptor> result = new ArrayList<>();
            DescriptorExtensionList<NodeProperty<?>, NodePropertyDescriptor> list = NodeProperty.all();
            for (NodePropertyDescriptor npd : list) {
                if (npd.isApplicable(vSphereCloudSlave.class)) {
                    result.add(npd);
                }
            }
            return result;
        }
    }

    private static String findWhichJenkinsThisVMBelongsTo(final VSphere vSphere, String cloneName) {
        final VirtualMachine vm;
        try {
            vm = vSphere.getVmByName(cloneName);
        } catch (VSphereException e) {
            LOGGER.log(
                    Level.WARNING,
                    "findWhichJenkinsThisVMBelongsTo(vSphere,\"" + cloneName + "\") failed to getVmByName.",
                    e);
            return null;
        }
        final VirtualMachineConfigInfo config = vm.getConfig();
        if (config == null) {
            // TODO: If this happens, it causes JENKINS-54521
            LOGGER.log(
                    Level.WARNING,
                    "findWhichJenkinsThisVMBelongsTo(vSphere,\"" + cloneName + "\") failed to getConfig.");
            return null;
        }
        final OptionValue[] extraConfigs = config.getExtraConfig();
        if (extraConfigs == null) {
            LOGGER.log(
                    Level.WARNING,
                    "findWhichJenkinsThisVMBelongsTo(vSphere,\"" + cloneName + "\") failed to getExtraConfig.");
            return null;
        }
        String vmJenkinsUrl = null;
        for (final OptionValue ec : extraConfigs) {
            final String configName = ec.getKey();
            final Object valueObject = ec.getValue();
            final String configValue = valueObject == null ? null : valueObject.toString();
            if (VSPHERE_ATTR_FOR_JENKINSURL.equals(configName)) {
                vmJenkinsUrl = configValue;
            }
        }
        return vmJenkinsUrl;
    }

    private Map<String, String> calculateExtraConfigParameters(final String cloneName, final TaskListener listener)
            throws IOException, InterruptedException {
        final EnvVars knownVariables = calculateVariablesForGuestInfo(cloneName, listener);
        final Map<String, String> result = new LinkedHashMap<String, String>();
        final String jenkinsUrl = Jenkins.getInstance().getRootUrl();
        if (jenkinsUrl != null) {
            result.put(VSPHERE_ATTR_FOR_JENKINSURL, jenkinsUrl);
        }
        List<? extends VSphereGuestInfoProperty> guestInfoConfig = this.guestInfoProperties;
        if (guestInfoConfig == null) {
            guestInfoConfig = Collections.emptyList();
        }
        for (final VSphereGuestInfoProperty property : guestInfoConfig) {
            final String name = property.getName();
            final String configuredValue = property.getValue();
            final String resolvedValue = Util.replaceMacro(configuredValue, knownVariables);
            result.put("guestinfo." + name, resolvedValue);
        }
        return result;
    }

    private EnvVars calculateVariablesForGuestInfo(final String cloneName, final TaskListener listener)
            throws IOException, InterruptedException {
        final EnvVars knownVariables = new EnvVars();
        // Maintenance note: If you update this method, you must also update the
        // UI help page to match.
        final String jenkinsUrl = Jenkins.getInstance().getRootUrl();
        if (jenkinsUrl != null) {
            addEnvVar(knownVariables, "JENKINS_URL", jenkinsUrl);
            addEnvVar(knownVariables, "HUDSON_URL", jenkinsUrl);
        }
        final String slaveSecret = JnlpSlaveAgentProtocol.SLAVE_SECRET.mac(cloneName);
        if (slaveSecret != null) {
            addEnvVar(knownVariables, "JNLP_SECRET", slaveSecret);
        }
        addEnvVars(knownVariables, listener, Jenkins.getInstance().getGlobalNodeProperties());
        addEnvVars(knownVariables, listener, this.nodeProperties);
        addEnvVar(knownVariables, "NODE_NAME", cloneName);
        addEnvVar(
                knownVariables,
                "NODE_LABELS",
                getLabelSet() == null
                        ? null
                        : getLabelSet().stream().map(Object::toString).collect(Collectors.joining(" ")));
        addEnvVar(knownVariables, "cluster", this.cluster);
        addEnvVar(knownVariables, "datastore", this.datastore);
        addEnvVar(knownVariables, "folder", this.folder);
        addEnvVar(knownVariables, "customizationSpec", this.customizationSpec);
        addEnvVar(knownVariables, "labelString", this.labelString);
        addEnvVar(knownVariables, "masterImageName", this.masterImageName);
        addEnvVar(knownVariables, "remoteFS", this.remoteFS);
        addEnvVar(knownVariables, "snapshotName", this.snapshotName);
        addEnvVar(knownVariables, "targetHost", this.targetHost);
        addEnvVar(knownVariables, "templateDescription", this.templateDescription);
        return knownVariables;
    }

    private static void addEnvVars(
            final EnvVars vars, final TaskListener listener, final Iterable<? extends NodeProperty<?>> nodeProperties)
            throws IOException, InterruptedException {
        if (nodeProperties != null) {
            for (final NodeProperty<?> nodeProperty : nodeProperties) {
                nodeProperty.buildEnvVars(vars, listener);
            }
        }
    }

    private static void addEnvVar(final EnvVars vars, final String name, final Object valueOrNull) {
        vars.put(name, valueOrNull == null ? "" : valueOrNull.toString());
    }
}
