package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction20t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.*;

/**
 * Dedicated services.jar Patcher for Xiaomi HyperOS 3.0 (Android 16 / SDK 36) China.
 * Preserves the exact, verified BroadcastController bytecode modification.
 */
public class Hyperos3A16CnServicesPatcher {

    public static PatchResult patchServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, Opcodes.getDefault());

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) in patcher engine");
            } else {
                System.out.println("  -> [WARNING] FcmWakeFilter ClassDef not found in patcher engine");
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            boolean targetFound = false;
            boolean wakeHookInjected = false;

            for (String entryName : entryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();

                boolean dexModified = false;
                List<ClassDef> classesList = new ArrayList<>();

                for (ClassDef cd : dexFile.getClasses()) {
                    String type = cd.getType();

                    if (type.equals("Lcom/android/server/am/BroadcastController;")) {
                        targetFound = true;
                        System.out.println("  -> Located BroadcastController in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("broadcastIntentLockedTraced")) {
                                int intentParamIdx = -1;
                                int pIdx = 0;
                                for (CharSequence pt : m.getParameterTypes()) {
                                    if (pt.toString().equals("Landroid/content/Intent;")) {
                                        intentParamIdx = pIdx;
                                        break;
                                    }
                                    pIdx++;
                                }

                                int ownLocals = m.getImplementation() == null ? 0
                                    : m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                if (intentParamIdx == -1 || m.getImplementation() == null || ownLocals < 1) {
                                    methods.add(m);
                                    continue;
                                }

                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int paramRegCount = 1; // p0 is this
                                for (CharSequence pt : m.getParameterTypes()) {
                                    String pType = pt.toString();
                                    paramRegCount += (pType.equals("J") || pType.equals("D")) ? 2 : 1;
                                }
                                int p0 = totalRegs - paramRegCount;

                                // Calculate exact parameter register for Intent
                                int intentReg = p0 + 1; // Start with first param
                                int curP = 0;
                                for (CharSequence pt : m.getParameterTypes()) {
                                    if (curP == intentParamIdx) break;
                                    String pType = pt.toString();
                                    intentReg += (pType.equals("J") || pType.equals("D")) ? 2 : 1;
                                    curP++;
                                }

                                System.out.println("  -> Injecting FcmWakeFilter hook into " + m.getName() + " (Intent reg: v" + intentReg + ")");

                                Label endLabel = mut.newLabelForIndex(0);

                                ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                    "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                    Collections.singletonList("Landroid/content/Intent;"), "V");

                                int cur = 0;
                                // 1. move-object/from16 v0, intentReg
                                mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, intentReg));
                                // 2. if-eqz v0, :endLabel
                                mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, endLabel));
                                // 3. invoke-static {v0}, FcmWakeFilter->applyFlags(Intent)V
                                mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, applyFlagsRef));

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                dexModified = true;
                                wakeHookInjected = true;
                            } else {
                                methods.add(m);
                            }
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else if (type.equals("Lcom/android/server/notification/NotificationAttentionHelper;")) {
                        System.out.println("  -> Located NotificationAttentionHelper in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("shouldMuteNotificationLocked") && m.getImplementation() != null) {
                                // Wrap only the two mute reasons this module is meant to lift (group
                                // suppression, recently-noisy rate limit). Every other reason - Do Not
                                // Disturb, only-alert-once updates, silent posts, listener hints - stays stock.
                                Method patched = wrapMuteReasons(m);
                                if (patched != null) {
                                    methods.add(patched);
                                    result.v5_group_alert_fix = true;
                                    result.v5_note = "NotificationAttentionHelper.shouldMuteNotificationLocked (Group Alert & Rate-Limit Filters)";
                                    dexModified = true;
                                } else {
                                    System.err.println("    -> [WARNING] group/rate-limit sites not found in shouldMuteNotificationLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("buzzBeepBlinkLocked") && m.getImplementation() != null) {
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                List<BuilderInstruction> insns = mut.getInstructions();

                                int soundMoveIdx = -1;
                                int vibMoveIdx = -1;
                                boolean afterSoundKey = false;
                                boolean afterVibKey = false;

                                for (int i = 0; i < insns.size(); i++) {
                                    BuilderInstruction ins = insns.get(i);
                                    String str = "";
                                    if (ins instanceof com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction) {
                                        str = ((com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction) ins).getReference().toString();
                                    }
                                    if (str.contains("mSoundNotificationKey")) {
                                        afterSoundKey = true;
                                    } else if (str.contains("mVibrateNotificationKey")) {
                                        afterVibKey = true;
                                    }

                                    if (afterSoundKey && !afterVibKey && soundMoveIdx == -1) {
                                        if (ins instanceof TwoRegisterInstruction &&
                                            (ins.getOpcode() == Opcode.MOVE_FROM16 || ins.getOpcode() == Opcode.MOVE || ins.getOpcode() == Opcode.MOVE_16)) {
                                            soundMoveIdx = i;
                                        }
                                    }

                                    if (afterVibKey && vibMoveIdx == -1) {
                                        if (ins instanceof TwoRegisterInstruction &&
                                            (ins.getOpcode() == Opcode.MOVE_FROM16 || ins.getOpcode() == Opcode.MOVE || ins.getOpcode() == Opcode.MOVE_16)) {
                                            vibMoveIdx = i;
                                        }
                                    }
                                }

                                if (soundMoveIdx != -1 && vibMoveIdx != -1) {
                                    System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate into buzzBeepBlinkLocked (soundIdx=" + soundMoveIdx + ", vibIdx=" + vibMoveIdx + ")");
                                    ImmutableMethodReference wrapRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldCancelEffectsOnUpdate",
                                        Collections.singletonList("Z"), "Z");

                                    // Inject for vib first (higher index so sound index remains unchanged)
                                    TwoRegisterInstruction vibMove = (TwoRegisterInstruction) insns.get(vibMoveIdx);
                                    int srcRegVib = vibMove.getRegisterB();
                                    mut.addInstruction(vibMoveIdx, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, srcRegVib, 0, 0, 0, 0, wrapRef));
                                    mut.addInstruction(vibMoveIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, srcRegVib));

                                    // Inject for sound
                                    TwoRegisterInstruction soundMove = (TwoRegisterInstruction) insns.get(soundMoveIdx);
                                    int srcRegSound = soundMove.getRegisterB();
                                    mut.addInstruction(soundMoveIdx, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, srcRegSound, 0, 0, 0, 0, wrapRef));
                                    mut.addInstruction(soundMoveIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, srcRegSound));

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v7_anti_mute_update = true;
                                    result.v7_note = "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked buzzBeepBlinkLocked sound & vibration abort race with FcmWakeFilter");
                                } else {
                                    System.err.println("    -> [WARNING] sound/vib move instructions not found in buzzBeepBlinkLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("playSound") && m.getImplementation() != null) {
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                List<BuilderInstruction> insns = mut.getInstructions();

                                int checkPlayIdx = -1;
                                int deniedIdx = -1;
                                for (int i = 0; i < insns.size(); i++) {
                                    BuilderInstruction ins = insns.get(i);
                                    if (ins instanceof ReferenceInstruction) {
                                        String ref = ((ReferenceInstruction) ins).getReference().toString();
                                        if (ref.contains("NotifAttentionHelper") && checkPlayIdx == -1) {
                                            checkPlayIdx = i + 1; // if-nez v3
                                        } else if (ref.contains("isDeniedPlaySound")) {
                                            deniedIdx = i + 2; // if-eqz v0
                                        }
                                    }
                                }

                                int playLocals = mut.getRegisterCount() - DexUtils.paramRegCount(m);
                                if (checkPlayIdx != -1 && deniedIdx != -1 && playLocals >= 1 &&
                                    DexUtils.paramTypeIs(m, 0, "Lcom/android/server/notification/NotificationRecord;") &&
                                    DexUtils.paramRegister(m, mut.getRegisterCount(), 0) >= 0 &&
                                    DexUtils.paramRegister(m, mut.getRegisterCount(), 0) < 16 &&
                                    insns.get(checkPlayIdx) instanceof BuilderInstruction21t &&
                                    insns.get(deniedIdx) instanceof BuilderInstruction21t) {

                                    int recordReg = DexUtils.paramTypeIs(m, 0, "Lcom/android/server/notification/NotificationRecord;")
                                        ? DexUtils.paramRegister(m, mut.getRegisterCount(), 0) : -1;
                                    Label playLabel = ((BuilderInstruction21t) insns.get(deniedIdx)).getTarget();
                                    Label focusPassLabel = ((BuilderInstruction21t) insns.get(checkPlayIdx)).getTarget();

                                    int shouldPlayReg = ((BuilderInstruction21t) insns.get(checkPlayIdx)).getRegisterA();
                                    int deniedReg = ((BuilderInstruction21t) insns.get(deniedIdx)).getRegisterA();

                                    ImmutableMethodReference getSbnRef = new ImmutableMethodReference(
                                        "Lcom/android/server/notification/NotificationRecord;", "getSbn",
                                        Collections.emptyList(), "Landroid/service/notification/StatusBarNotification;");
                                    ImmutableMethodReference getPkgRef = new ImmutableMethodReference(
                                        "Landroid/service/notification/StatusBarNotification;", "getPackageName",
                                        Collections.emptyList(), "Ljava/lang/String;");
                                    ImmutableMethodReference bypassRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassAlertRateLimit",
                                        Collections.singletonList("Ljava/lang/String;"), "Z");

                                    // 1. Hook deniedIdx return gate first (higher index, so checkPlayIdx remains constant)
                                    Label condDeniedReturn = mut.newLabelForIndex(deniedIdx + 1);
                                    int cur = deniedIdx + 1;
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, recordReg, 0, 0, 0, 0, getSbnRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, getPkgRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, bypassRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, condDeniedReturn));
                                    mut.addInstruction(cur++, shouldPlayReg < 16
                                        ? new BuilderInstruction11n(Opcode.CONST_4, shouldPlayReg, 1)
                                        : new BuilderInstruction21s(Opcode.CONST_16, shouldPlayReg, 1));
                                    mut.addInstruction(cur++, deniedReg < 16
                                        ? new BuilderInstruction11n(Opcode.CONST_4, deniedReg, 0)
                                        : new BuilderInstruction21s(Opcode.CONST_16, deniedReg, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction20t(Opcode.GOTO_16, playLabel));

                                    // 2. Hook checkPlayIdx gate second (lower index)
                                    // If focus check failed (v3 == 0), check FCM whitelist before logging/aborting
                                    Label condFocusFailed = mut.newLabelForIndex(checkPlayIdx + 1);
                                    int curFocus = checkPlayIdx + 1;
                                    mut.addInstruction(curFocus++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, recordReg, 0, 0, 0, 0, getSbnRef));
                                    mut.addInstruction(curFocus++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
                                    mut.addInstruction(curFocus++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, getPkgRef));
                                    mut.addInstruction(curFocus++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
                                    mut.addInstruction(curFocus++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, bypassRef));
                                    mut.addInstruction(curFocus++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
                                    mut.addInstruction(curFocus++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, condFocusFailed));
                                    mut.addInstruction(curFocus++, shouldPlayReg < 16
                                        ? new BuilderInstruction11n(Opcode.CONST_4, shouldPlayReg, 1)
                                        : new BuilderInstruction21s(Opcode.CONST_16, shouldPlayReg, 1));
                                    mut.addInstruction(curFocus++, deniedReg < 16
                                        ? new BuilderInstruction11n(Opcode.CONST_4, deniedReg, 0)
                                        : new BuilderInstruction21s(Opcode.CONST_16, deniedReg, 0));
                                    mut.addInstruction(curFocus++, new BuilderInstruction20t(Opcode.GOTO_16, focusPassLabel));

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v14_playsound_unthrottle = true;
                                    result.v14_note = "NotificationAttentionHelper.playSound (Focus & isDenied Gate Bypass)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked NotificationAttentionHelper.playSound with unthrottled focus and denied bypass");
                                } else {
                                    System.err.println("    -> [WARNING] target instructions not found in playSound");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else {
                        classesList.add(cd);
                    }
                }

                // Inject FcmWakeFilter into designated carrier entry to prevent 64K method table overflow
                if (entryName.equals(carrierEntryName) && !fcmFilterClassDefs.isEmpty()) {
                    classesList.addAll(fcmFilterClassDefs);
                    dexModified = true;
                    System.out.println("  -> [PASS] Injected " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) into carrier entry " + entryName);
                }

                if (dexModified) {
                    final Set<ClassDef> classesSet = new LinkedHashSet<>(classesList);
                    DexFile outDexFile = new DexFile() {
                        @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
                        @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                    };

                    File tempDex = new File(workDir, "patched_hyperos3_a16_cn_" + entryName);
                    DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
                    byte[] patchedBytes = java.nio.file.Files.readAllBytes(tempDex.toPath());
                    tempDex.delete();

                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // If carrierEntryName was a newly allocated DEX entry (not present in original JAR), synthesize it
            if (!fcmFilterClassDefs.isEmpty() && !replacementDexMap.containsKey(carrierEntryName)) {
                final Set<ClassDef> classesSet = new LinkedHashSet<>(fcmFilterClassDefs);
                DexFile outDexFile = new DexFile() {
                    @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
                    @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                };

                File tempDex = new File(workDir, "patched_hyperos3_a16_cn_" + carrierEntryName);
                DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
                byte[] patchedBytes = java.nio.file.Files.readAllBytes(tempDex.toPath());
                tempDex.delete();

                replacementDexMap.put(carrierEntryName, patchedBytes);
                System.out.println("  -> [PASS] Injected FcmWakeFilter ClassDef into newly allocated carrier entry " + carrierEntryName);
            }

            if (!targetFound || replacementDexMap.isEmpty()) {
                result.details = "Target class Lcom/android/server/am/BroadcastController; not found in services.jar";
                return result;
            }
            if (!wakeHookInjected) {
                result.details = "BroadcastController.broadcastIntentLockedTraced(..., Intent, ...) not found or not hookable in services.jar";
                return result;
            }

            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            result.success = true;
            result.v1_wake_flag = true;
            result.v1_note = "BroadcastController.broadcastIntentLockedTraced";
            result.details = "Vector 1 (Dynamic FCM Wake Filter Hook) successfully applied to HyperOS 3.0 A16 CN services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during HyperOS 3.0 A16 CN services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }
    /**
     * In shouldMuteNotificationLocked, routes two stock decisions through FcmWakeFilter:
     *   suppressAlertingDueToGrouping() -> FcmWakeFilter.shouldSuppressGrouping(Z)Z   (GROUP_ALERT_BYPASS)
     *   isAlertRateLimited(pkg)         -> FcmWakeFilter.filterAlertRateLimited(ZLjava/lang/String;)Z (UNTHROTTLE_ALERT)
     * Each wrap rewrites only the register the stock code just produced, right after its
     * move-result, so no other mute reason (DND, only-alert-once, silent) is touched.
     * Returns null when neither site can be wrapped safely.
     */
    private static Method wrapMuteReasons(Method m) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();
        int groupIdx = -1, groupReg = -1, rateIdx = -1, rateReg = -1, ratePkgReg = -1;
        for (int i = 0; i + 1 < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (!(ins instanceof BuilderInstruction35c)) continue;
            Reference ref = ((BuilderInstruction35c) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            BuilderInstruction next = insns.get(i + 1);
            if (next.getOpcode() != Opcode.MOVE_RESULT) continue;
            int resReg = ((OneRegisterInstruction) next).getRegisterA();
            if (resReg >= 16) continue;
            if (groupIdx == -1 && mr.getName().equals("suppressAlertingDueToGrouping")
                    && mr.getReturnType().equals("Z") && mr.getParameterTypes().isEmpty()) {
                groupIdx = i + 1;
                groupReg = resReg;
            } else if (rateIdx == -1 && mr.getName().equals("isAlertRateLimited") && mr.getReturnType().equals("Z")
                    && mr.getParameterTypes().size() == 1
                    && mr.getParameterTypes().get(0).toString().equals("Ljava/lang/String;")) {
                int pkgReg = ((BuilderInstruction35c) ins).getRegisterD(); // {stats, pkg}
                if (((BuilderInstruction35c) ins).getRegisterCount() == 2 && pkgReg < 16) {
                    rateIdx = i + 1;
                    rateReg = resReg;
                    ratePkgReg = pkgReg;
                }
            }
        }
        if (groupIdx == -1 && rateIdx == -1) return null;
        ImmutableMethodReference groupRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldSuppressGrouping",
            Collections.singletonList("Z"), "Z");
        ImmutableMethodReference rateRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "filterAlertRateLimited",
            Arrays.asList("Z", "Ljava/lang/String;"), "Z");
        // Insert at the higher index first so the lower one stays valid.
        int[][] sites = groupIdx > rateIdx
            ? new int[][] { {groupIdx, groupReg, -1}, {rateIdx, rateReg, ratePkgReg} }
            : new int[][] { {rateIdx, rateReg, ratePkgReg}, {groupIdx, groupReg, -1} };
        for (int[] site : sites) {
            if (site[0] == -1) continue;
            boolean isRate = site[2] >= 0;
            BuilderInstruction35c call = isRate
                ? new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, site[1], site[2], 0, 0, 0, rateRef)
                : new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, site[1], 0, 0, 0, 0, groupRef);
            mut.addInstruction(site[0] + 1, call);
            mut.addInstruction(site[0] + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, site[1]));
            System.out.println("    -> [PASS] Wrapped " + (isRate ? "isAlertRateLimited" : "suppressAlertingDueToGrouping")
                + " result (v" + site[1] + ") with FcmWakeFilter");
        }
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
}
