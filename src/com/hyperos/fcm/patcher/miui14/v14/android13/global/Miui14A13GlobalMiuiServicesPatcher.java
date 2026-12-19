package com.hyperos.fcm.patcher.miui14.v14.android13.global;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderTryBlock;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.*;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.*;

/**
 * Dedicated miui-services.jar Patcher for MIUI 14 (Android 13 / SDK 33) Global.
 * Hooks GreezeManagerService (noteGreezeCallee + checkGreezeAllowRequest) for Screen-OFF thaw,
 * confirms GMS Quick-Freeze is N/A, and verifies IS_INTERNATIONAL_BUILD autostart bypass.
 */
public class Miui14A13GlobalMiuiServicesPatcher {

    private static final String GREEZE_CLASS = "Lcom/miui/server/greeze/GreezeManagerService;";
    private static final String BQ_IMPL_CLASS = "Lcom/android/server/am/BroadcastQueueImpl;";
    private static final String BQ_MODERN_CLASS = "Lcom/android/server/am/BroadcastQueueModernStubImpl;";

    public static PatchResult patchMiuiServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[MIUI 14 / A13 Global miui-services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            for (String en : entryNames) {
                if (en != null && en.contains("/")) {
                    result.success = false;
                    result.details = "Unsupported DEX v041 multi-DEX container entry '" + en
                        + "' in miui-services.jar (fail-closed to prevent sub-DEX loss)";
                    System.err.println("  -> [FAIL] " + result.details);
                    return result;
                }
            }

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) for miui-services.jar injection");
            } else {
                result.success = false;
                result.details = "FcmWakeFilter ClassDef not found in patcher engine; aborting to prevent unlinked bytecode";
                System.err.println("  -> [FAIL] " + result.details);
                return result;
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            // Pre-scan max safe DEX API and duplicate class types across entries (ported ROM spill protection).
            int maxEntryApi = 0;
            Set<String> preSeenTypes = new HashSet<>();
            Set<String> duplicateTypes = new HashSet<>();
            for (String en : entryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> preEntry = container.getEntry(en);
                if (preEntry == null) continue;
                DexBackedDexFile preDex = preEntry.getDexFile();
                if (preDex.getOpcodes() != null) {
                    maxEntryApi = Math.max(maxEntryApi, preDex.getOpcodes().api);
                }
                for (ClassDef cd : preDex.getClasses()) {
                    String t = cd.getType();
                    if (!DexUtils.isFcmWakeFilterType(t) && !preSeenTypes.add(t)) {
                        duplicateTypes.add(t);
                    }
                }
            }
            int safeDetectedApi = Math.min(34, Math.max(29, maxEntryApi));
            Opcodes detectedOpcodes = Opcodes.forApi(safeDetectedApi);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Map<String, Integer> spilledOriginDexIdx = new HashMap<>();
            boolean greezeFound = false;
            boolean bqFound = false;
            int greezeOccurrences = 0;
            int firstGreezeDexIdx = Integer.MAX_VALUE;
            boolean firstGreezeV2 = false;
            boolean firstGreezeV3 = false;
            String firstGreezeV2Note = "";
            String firstGreezeV3Note = "";
            int bqImplOccurrences = 0;
            int firstBqImplDexIdx = Integer.MAX_VALUE;
            boolean firstBqImplV4 = false;
            boolean bqImplAnyPatched = false;
            String firstBqImplV4Note = "";
            int bqModernOccurrences = 0;
            int firstBqModernDexIdx = Integer.MAX_VALUE;
            boolean firstBqModernV4 = false;
            boolean bqModernAnyPatched = false;
            String firstBqModernV4Note = "";

            List<String> orderedEntryNames = new ArrayList<>(entryNames);
            orderedEntryNames.sort(Comparator.comparingInt(DexUtils::parseDexIndex));
            if (orderedEntryNames.remove(carrierEntryName)) {
                orderedEntryNames.add(carrierEntryName);
            }

            for (String entryName : orderedEntryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();
                Opcodes rawEntryOpcodes = DexUtils.resolveOpcodes(dexFile, detectedOpcodes);
                int entryApi = rawEntryOpcodes != null ? rawEntryOpcodes.api : safeDetectedApi;
                int safeEntryApi = entryName.equals(carrierEntryName)
                    ? Math.min(34, Math.max(safeDetectedApi, entryApi))
                    : Math.min(34, Math.max(29, entryApi));
                Opcodes entryOpcodes = Opcodes.forApi(safeEntryApi);
                int curEntryDexIdx = DexUtils.parseDexIndex(entryName);

                boolean dexModified = false;
                List<ClassDef> classesList = new ArrayList<>();

                for (ClassDef cd : dexFile.getClasses()) {
                    String type = cd.getType();
                    if (DexUtils.isFcmWakeFilterType(type)) {
                        // Strip any pre-existing FcmWakeFilter classes so re-patching is idempotent.
                        dexModified = true;
                        continue;
                    }

                    // Vector 2 & 3: GreezeManagerService
                    if (type.equals(GREEZE_CLASS)) {
                        greezeFound = true;
                        greezeOccurrences++;
                        int curDexIdx = curEntryDexIdx;
                        if (greezeOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate GreezeManagerService found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located GreezeManagerService in " + entryName);
                        }

                        boolean hookedRestrictAction = false;
                        boolean hookedNeedAllow = false;
                        boolean classV3 = false;
                        String classV3Note = "";

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            // 1. Hook isRestrictBackgroundAction(String localhost, int callerUid, String callerPkgName, int calleeUid, String calleePkgName)Z
                            if (m.getName().equals("isRestrictBackgroundAction") && m.getImplementation() != null) {
                                int paramCount = m.getParameterTypes().size();
                                int ownLocals = m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                boolean sigOk = paramCount == 5
                                    && !AccessFlags.STATIC.isSet(m.getAccessFlags())
                                    && ("Z".equals(m.getReturnType()) || "I".equals(m.getReturnType()))
                                    && DexUtils.paramTypeIs(m, 0, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 1, "I")
                                    && DexUtils.paramTypeIs(m, 2, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 3, "I")
                                    && DexUtils.paramTypeIs(m, 4, "Ljava/lang/String;")
                                    && ownLocals >= 1;

                                if (sigOk && methodCallsFcmWakeFilter(m, "noteGreezeCallee")) {
                                    System.out.println("    -> [PASS] isRestrictBackgroundAction already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    hookedRestrictAction = true;
                                } else if (sigOk) {
                                    MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                    int totalRegs = mut.getRegisterCount();
                                    int pCallee = DexUtils.paramRegister(m, totalRegs, 4); // calleePkgName
                                    if (pCallee < 0) {
                                        methods.add(m);
                                        continue;
                                    }

                                    System.out.println("    -> Injecting noteGreezeCallee + TryBlock-safe clearGreezeCallee hook into isRestrictBackgroundAction (5 params, callee=v" + pCallee + ")");
                                    ImmutableMethodReference noteCalleeRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "noteGreezeCallee",
                                        Collections.singletonList("Ljava/lang/String;"), "V");
                                    ImmutableMethodReference clearCalleeRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "clearGreezeCallee",
                                        Collections.emptyList(), "V");

                                    // Collect true method-exiting instructions:
                                    // - All RETURN* instructions exit the method. If inside a TryBlock, reroute via
                                    //   non-throwing GOTO_32 to an out-of-try trampoline so no new exception edge is
                                    //   added to catch handlers and TryBlock boundaries remain intact.
                                    // - Only THROW instructions strictly outside all TryBlocks directly exit the method
                                    //   (try-covered THROWs jump to catch/finally/monitor-exit handlers and must not
                                    //   prematurely clear sPendingCallee or be shifted across TryBlock boundaries).
                                    List<BuilderInstruction> origInsns = mut.getInstructions();
                                    List<Integer> exitIndices = new ArrayList<>();
                                    for (int ri = 0; ri < origInsns.size(); ri++) {
                                        Opcode rop = origInsns.get(ri).getOpcode();
                                        if (rop == Opcode.RETURN || rop == Opcode.RETURN_VOID
                                                || rop == Opcode.RETURN_OBJECT || rop == Opcode.RETURN_WIDE) {
                                            exitIndices.add(ri);
                                        } else if (rop == Opcode.THROW && !isCoveredByTryBlock(mut, ri)) {
                                            exitIndices.add(ri);
                                        }
                                    }
                                    for (int k = exitIndices.size() - 1; k >= 0; k--) {
                                        int exitIdx = exitIndices.get(k);
                                        BuilderInstruction exitIns = mut.getInstructions().get(exitIdx);
                                        Opcode eop = exitIns.getOpcode();
                                        int exitReg = (exitIns instanceof OneRegisterInstruction)
                                            ? ((OneRegisterInstruction) exitIns).getRegisterA() : -1;
                                        BuilderInstruction clonedExit = (eop == Opcode.RETURN_VOID)
                                            ? new BuilderInstruction10x(Opcode.RETURN_VOID)
                                            : new BuilderInstruction11x(eop, exitReg);
                                        if (isCoveredByTryBlock(mut, exitIdx)) {
                                            // Inside TryBlock: append out-of-try trampoline at method tail and jump with
                                            // non-throwing GOTO_32 so TryBlock [start, end) and catch verifier types stay untouched.
                                            int trampIdx = mut.getInstructions().size();
                                            mut.addInstruction(new BuilderInstruction35c(
                                                Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, clearCalleeRef));
                                            mut.addInstruction(clonedExit);
                                            Label trampLabel = mut.newLabelForIndex(trampIdx);
                                            mut.replaceInstruction(exitIdx, new BuilderInstruction30t(Opcode.GOTO_32, trampLabel));
                                        } else {
                                            // Outside all TryBlocks: replace exit instruction in-place so branch labels
                                            // targeting it run clearGreezeCallee() first while keeping tb.end intact.
                                            mut.replaceInstruction(exitIdx, new BuilderInstruction35c(
                                                Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, clearCalleeRef));
                                            if (exitIdx + 1 >= mut.getInstructions().size()) {
                                                mut.addInstruction(clonedExit);
                                            } else {
                                                mut.addInstruction(exitIdx + 1, clonedExit);
                                            }
                                        }
                                    }
                                    mut.addInstruction(0, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, pCallee));
                                    mut.addInstruction(1, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, noteCalleeRef));

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    hookedRestrictAction = true;
                                    dexModified = true;
                                } else {
                                    if (paramCount == 5) {
                                        System.err.println("    -> [SKIP] isRestrictBackgroundAction has an unexpected signature/frame");
                                    }
                                    methods.add(m);
                                }

                            // 2. Hook isNeedAllowRequest(int callerUid, String callerPkgName, int calleeUid)Z
                            } else if (m.getName().equals("isNeedAllowRequest") && m.getImplementation() != null) {
                                int paramCount = m.getParameterTypes().size();
                                int ownLocals = m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                boolean returnOk = m.getReturnType().equals("Z") || m.getReturnType().equals("I");
                                boolean sigOk = paramCount == 3
                                    && !AccessFlags.STATIC.isSet(m.getAccessFlags())
                                    && returnOk
                                    && DexUtils.paramTypeIs(m, 0, "I")
                                    && DexUtils.paramTypeIs(m, 1, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 2, "I")
                                    && ownLocals >= 1;

                                if (sigOk && methodCallsFcmWakeFilter(m, "checkGreezeAllowRequest")) {
                                    System.out.println("    -> [PASS] isNeedAllowRequest already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    hookedNeedAllow = true;
                                } else if (sigOk) {
                                    MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                    int totalRegs = mut.getRegisterCount();
                                    int pCaller = DexUtils.paramRegister(m, totalRegs, 1); // callerPkgName
                                    if (pCaller < 0) {
                                        methods.add(m);
                                        continue;
                                    }

                                    System.out.println("    -> Injecting checkGreezeAllowRequest hook into isNeedAllowRequest (3 params, caller=v" + pCaller + ")");
                                    Label stockLabel = mut.newLabelForIndex(0);

                                    ImmutableMethodReference checkAllowRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "checkGreezeAllowRequest",
                                        Collections.singletonList("Ljava/lang/String;"), "I");

                                    int cur = 0;
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, pCaller));
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, checkAllowRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_LTZ, 0, stockLabel)); // -1 -> stock policy
                                    if (m.getReturnType().equals("Z")) {
                                        // Explicitly normalize int result (0/1) into boolean constants for strict ART verification.
                                        int falseIdx = cur;
                                        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
                                        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
                                        Label retFalse = mut.newLabelForIndex(falseIdx);
                                        mut.addInstruction(falseIdx, new BuilderInstruction21t(Opcode.IF_EQZ, 0, retFalse));
                                        mut.addInstruction(falseIdx + 1, new BuilderInstruction11n(Opcode.CONST_4, 0, 1));
                                        mut.addInstruction(falseIdx + 2, new BuilderInstruction11x(Opcode.RETURN, 0));
                                    } else {
                                        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0)); // 1 -> allow thaw, 0 -> deny
                                    }

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    hookedNeedAllow = true;
                                    dexModified = true;
                                } else {
                                    if (paramCount == 3) {
                                        System.err.println("    -> [SKIP] isNeedAllowRequest has an unexpected signature/frame");
                                    }
                                    methods.add(m);
                                }

                            // 3. Optional triggerGMSLimitAction (Vector 3)
                            } else if (m.getName().equals("triggerGMSLimitAction") && m.getReturnType().equals("V") && m.getImplementation() != null) {
                                int stubRegs = DexUtils.paramRegCount(m);
                                System.out.println("    -> Rewriting triggerGMSLimitAction("
                                    + String.join("", m.getParameterTypes()) + ")V to return-void (" + stubRegs + " regs)");
                                List<com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction> insns = Collections.singletonList(
                                    new com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x(Opcode.RETURN_VOID)
                                );
                                com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation newImpl =
                                    new com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation(
                                        stubRegs, insns, null, null);
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), newImpl));
                                result.v3_gms_quickfreeze = true;
                                classV3 = true;
                                classV3Note = "triggerGMSLimitAction neutralized";
                                dexModified = true;
                            } else {
                                methods.add(m);
                            }
                        }

                        boolean classV2 = hookedRestrictAction && hookedNeedAllow;
                        String classV2Note = "";
                        if (classV2) {
                            result.v2_screenoff_thaw = true;
                            classV2Note = "GreezeManagerService (isRestrictBackgroundAction + isNeedAllowRequest)";
                            System.out.println("    -> [PASS] Dual-hook Screen-OFF thaw engine verified in GreezeManagerService");
                        }

                        // Vector 3 status for MIUI 14 (absent triggerGMSLimitAction is safe N/A;
                        // check by name regardless of return type so a non-void variant is not misclassified N/A).
                        boolean hasTriggerMethod = false;
                        for (Method origM : cd.getMethods()) {
                            if (origM.getName().equals("triggerGMSLimitAction")) {
                                hasTriggerMethod = true;
                                break;
                            }
                        }
                        if (!hasTriggerMethod) {
                            classV3 = true;
                            classV3Note = "N/A on MIUI 14 (triggerGMSLimitAction absent - no GMS quick-freeze deadlock)";
                            if (!result.v3_gms_quickfreeze) {
                                result.v3_gms_quickfreeze = true;
                                System.out.println("    -> [PASS] Vector 3 marked N/A (safe on MIUI 14)");
                            }
                        }

                        if (curDexIdx < firstGreezeDexIdx) {
                            firstGreezeDexIdx = curDexIdx;
                            firstGreezeV2 = classV2;
                            firstGreezeV3 = classV3;
                            firstGreezeV2Note = classV2Note;
                            firstGreezeV3Note = classV3Note;
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 4: BroadcastQueueImpl / BroadcastQueueModernStubImpl.checkApplicationAutoStart
                    } else if (type.equals(BQ_IMPL_CLASS) || type.equals(BQ_MODERN_CLASS)) {
                        bqFound = true;
                        boolean isModern = type.equals(BQ_MODERN_CLASS);
                        String classLabel = isModern ? "BroadcastQueueModernStubImpl" : "BroadcastQueueImpl";
                        int curDexIdx = curEntryDexIdx;
                        int occ = isModern ? ++bqModernOccurrences : ++bqImplOccurrences;
                        if (occ > 1) {
                            System.out.println("  -> [WARNING] Duplicate " + classLabel + " found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located " + classLabel + " in " + entryName);
                        }

                        boolean classV4 = false;
                        String classV4Note = "";
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkApplicationAutoStart") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldAllowC2dmAutoStart")
                                        && !methodReadsIsInternationalBuild(m)) {
                                    System.out.println("    -> [PASS] " + classLabel + ".checkApplicationAutoStart already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    classV4 = true;
                                    classV4Note = classLabel + ".checkApplicationAutoStart (FcmWakeFilter RECEIVE+REGISTRATION)";
                                    continue;
                                }
                                System.out.println("    -> Patching checkApplicationAutoStart for C2DM RECEIVE+REGISTRATION AutoStart bypass");
                                String[] v4NoteHolder = new String[1];
                                Method patchedV4 = DexUtils.patchCheckApplicationAutoStart(m, classLabel, v4NoteHolder);
                                if (patchedV4 != null) {
                                    methods.add(patchedV4);
                                    classV4 = true;
                                    classV4Note = v4NoteHolder[0] != null ? v4NoteHolder[0] : (classLabel + ".checkApplicationAutoStart");
                                    if (patchedV4 != m) {
                                        dexModified = true;
                                    }
                                } else {
                                    System.err.println("    -> [WARNING] checkApplicationAutoStart hook targets not found in " + classLabel);
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }

                        if (isModern) {
                            if (classV4) bqModernAnyPatched = true;
                            if (curDexIdx < firstBqModernDexIdx) {
                                firstBqModernDexIdx = curDexIdx;
                                firstBqModernV4 = classV4;
                                firstBqModernV4Note = classV4Note;
                            }
                        } else {
                            if (classV4) bqImplAnyPatched = true;
                            if (curDexIdx < firstBqImplDexIdx) {
                                firstBqImplDexIdx = curDexIdx;
                                firstBqImplV4 = classV4;
                                firstBqImplV4Note = classV4Note;
                            }
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    } else {
                        classesList.add(cd);
                    }
                }

                // Inject FcmWakeFilter and any spilled classes into designated carrier entry
                if (entryName.equals(carrierEntryName)) {
                    if (!fcmFilterClassDefs.isEmpty()) {
                        classesList.addAll(fcmFilterClassDefs);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) into carrier entry " + entryName);
                    }
                    if (!spilledClasses.isEmpty()) {
                        mergeSpilledWithPriority(classesList, curEntryDexIdx, spilledClasses, spilledOriginDexIdx);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    int prevSpillSize = spilledClasses.size();
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_miui14_a13_global_miui_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes,
                        t -> isProtectedClass(t) || duplicateTypes.contains(t));
                    for (int si = prevSpillSize; si < spilledClasses.size(); si++) {
                        spilledOriginDexIdx.putIfAbsent(spilledClasses.get(si).getType(), curEntryDexIdx);
                    }
                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // Synthesize newly allocated carrier/overflow DEX entry (or entries if > 64K spilled)
            if (!replacementDexMap.containsKey(carrierEntryName) && (!fcmFilterClassDefs.isEmpty() || !spilledClasses.isEmpty())) {
                List<ClassDef> carrierClasses = new ArrayList<>();
                carrierClasses.addAll(fcmFilterClassDefs);
                carrierClasses.addAll(spilledClasses);
                spilledClasses.clear();
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_miui_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t));
            }

            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_miui_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t));
            }

            if (firstGreezeDexIdx != Integer.MAX_VALUE) {
                result.v2_screenoff_thaw = firstGreezeV2;
                result.v2_note = firstGreezeV2 ? firstGreezeV2Note : "";
                result.v3_gms_quickfreeze = firstGreezeV3;
                result.v3_note = firstGreezeV3 ? firstGreezeV3Note : "";
            }

            boolean bqImplShadowed = bqImplAnyPatched && !firstBqImplV4;
            boolean bqModernShadowed = bqModernAnyPatched && !firstBqModernV4;
            if (!bqImplShadowed && !bqModernShadowed && (firstBqImplV4 || firstBqModernV4)) {
                result.v4_autostart_bypass = true;
                if (firstBqImplV4 && firstBqModernV4) {
                    result.v4_note = firstBqImplV4Note + " + " + firstBqModernV4Note;
                } else {
                    result.v4_note = firstBqImplV4 ? firstBqImplV4Note : firstBqModernV4Note;
                }
            } else {
                result.v4_autostart_bypass = false;
                result.v4_note = "";
            }

            if (!greezeFound || !result.v2_screenoff_thaw) {
                result.details += "[FAIL] Vector 2: GreezeManagerService screen-off thaw hooks could not be injected. ";
            }
            if (!result.v3_gms_quickfreeze) {
                result.details += "[FAIL] Vector 3: GreezeManagerService.triggerGMSLimitAction() not neutralized in primary DEX. ";
            }
            if (!bqFound || !result.v4_autostart_bypass) {
                result.details += "[FAIL] Vector 4: checkApplicationAutoStart autostart bypass not found or shadowed in primary DEX. ";
            }

            if (!result.isAllMiuiServicesSuccess()) {
                result.success = false;
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[MIUI 14 / A13 Global miui-services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            // Populate explicit N/A notes for HyperOS-only vectors so patch_report.json renders neutral badges on MIUI 14.
            result.v8_note = "N/A on MIUI 14";
            result.v9_note = "N/A on MIUI 14 (no AurogonFilterManager)";
            result.v14_note = "N/A on MIUI 14";
            result.v17_note = "N/A on MIUI 14";
            result.v18_note = "N/A on MIUI 14";
            result.v19_note = "N/A on MIUI 14";
            result.v20_note = "N/A on MIUI 14";
            result.v21_note = "N/A on MIUI 14";

            result.success = true;
            result.details = "Vectors 2, 3, 4 successfully applied to MIUI 14 A13 Global miui-services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during MIUI 14 A13 Global miui-services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static boolean isCoveredByTryBlock(MutableMethodImplementation mut, int insIdx) {
        if (mut == null || mut.getTryBlocks() == null) return false;
        for (BuilderTryBlock tb : mut.getTryBlocks()) {
            int start = tb.start.getLocation().getIndex();
            int end = tb.end.getLocation().getIndex();
            if (insIdx >= start && insIdx < end) {
                return true;
            }
        }
        return false;
    }

    private static boolean methodCallsFcmWakeFilter(Method m, String... methodNames) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            if (!"Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())) continue;
            if (methodNames == null || methodNames.length == 0) return true;
            for (String name : methodNames) {
                if (name.equals(mr.getName())) return true;
            }
        }
        return false;
    }

    private static boolean methodReadsIsInternationalBuild(Method m) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference) {
                FieldReference fr = (FieldReference) ref;
                if ("IS_INTERNATIONAL_BUILD".equals(fr.getName()) && fr.getDefiningClass().contains("Build")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void mergeSpilledWithPriority(List<ClassDef> carrierClasses,
                                                 int carrierDexIdx,
                                                 List<ClassDef> spilledClasses,
                                                 Map<String, Integer> spilledOriginDexIdx) {
        Map<String, Integer> existingIndex = new HashMap<>();
        for (int i = 0; i < carrierClasses.size(); i++) {
            existingIndex.putIfAbsent(carrierClasses.get(i).getType(), i);
        }
        for (ClassDef sc : spilledClasses) {
            String t = sc.getType();
            Integer idx = existingIndex.get(t);
            if (idx == null) {
                existingIndex.put(t, carrierClasses.size());
                carrierClasses.add(sc);
            } else {
                int originIdx = spilledOriginDexIdx.getOrDefault(t, Integer.MAX_VALUE);
                if (originIdx < carrierDexIdx) {
                    carrierClasses.set(idx, sc);
                }
            }
        }
    }

    private static boolean isProtectedClass(String type) {
        return GREEZE_CLASS.equals(type)
            || BQ_IMPL_CLASS.equals(type)
            || BQ_MODERN_CLASS.equals(type)
            || DexUtils.isFcmWakeFilterType(type);
    }
}
