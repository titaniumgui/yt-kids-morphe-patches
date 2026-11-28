package app.kidsfilter.patches.allowlist

import app.kidsfilter.patches.shared.Constants.COMPATIBILITY_YOUTUBE_KIDS
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val GATE_ACTIVITY = "app.kidsfilter.extension.GateActivity"

private const val PREFERENCE_CLASS = "Landroidx/preference/Preference;"
private const val PREFERENCE_SCREEN_CLASS = "Landroidx/preference/PreferenceScreen;"

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private fun Instruction.fieldRef() = (this as? ReferenceInstruction)?.reference as? FieldReference

private fun Instruction.methodRef() = (this as? ReferenceInstruction)?.reference as? MethodReference

private fun Method.firstCheckCastType(): String {
    val type = instructions.firstOrNull { it.opcode == Opcode.CHECK_CAST }
        ?.let { ((it as ReferenceInstruction).reference as TypeReference).type }
        ?: throw PatchException("No check-cast in $definingClass->$name")
    if (type.startsWith("Ljava/") || type.startsWith("Landroid/")) {
        throw PatchException("Unexpected renderer type $type in $definingClass->$name")
    }
    return type
}

/** "Lxhh;" -> "xhh", "La/b/C;" -> "a.b.C" (Class.getName format). */
private fun String.toJavaClassName() = substring(1, length - 1).replace('/', '.')

private fun Instruction.writesRegister(register: Int): Boolean {
    if (!opcode.setsRegister()) return false
    val written = when (this) {
        is OneRegisterInstruction -> registerA
        is TwoRegisterInstruction -> registerA
        else -> return false
    }
    return written == register || (opcode.setsWideRegister() && written + 1 == register)
}

/**
 * Declares the transparent proxy activity that runs the app's parental gate and receives its
 * result (see the extension GateActivity).
 */
internal val gateActivityManifestPatch = patch(
    description = "Declares the parental gate proxy activity used by the channel allow-list.",
) {
    execute {
        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").first()
            application.appendChild("activity") {
                setAttribute("android:name", GATE_ACTIVITY)
                setAttribute("android:exported", "false")
                setAttribute("android:excludeFromRecents", "true")
                setAttribute("android:theme", "@android:style/Theme.Translucent.NoTitleBar")
                setAttribute(
                    "android:configChanges",
                    "keyboard|keyboardHidden|orientation|screenLayout|screenSize|smallestScreenSize|uiMode",
                )
            }
        }
    }
}

@Suppress("unused")
val channelAllowListPatch = patch(
    name = "Channel allow-list",
    description = "Only shows and plays videos from channels a parent has allowed. " +
        "Adds an \"Allow this channel\" button and an \"Allowed channels\" settings entry, " +
        "both protected by the app's parental gate.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_YOUTUBE_KIDS)

    dependsOn(gateActivityManifestPatch)

    extendWith("extensions/extension.mpe")

    execute {
        // region Extension init.

        MainActivityOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->init(Landroid/app/Activity;)V",
        )

        // endregion

        // region Tell the extension which proto classes are video / channel tiles.

        val videoTileType = VideoTilePresenterBindFingerprint.originalMethod.firstCheckCastType()
        val channelTileType = ChannelTilePresenterBindFingerprint.originalMethod.firstCheckCastType()
        if (videoTileType == channelTileType) {
            throw PatchException("Video and channel tile renderer types are identical: $videoTileType")
        }

        ExtensionVideoTileClassFingerprint.method.addInstructions(
            0,
            """
                const-string v0, "${videoTileType.toJavaClassName()}"
                return-object v0
            """,
        )
        ExtensionChannelTileClassFingerprint.method.addInstructions(
            0,
            """
                const-string v0, "${channelTileType.toJavaClassName()}"
                return-object v0
            """,
        )

        // endregion

        // region Playback gate: player request builder (p1 = videoId).

        PlayerRequestBuilderFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXTENSION_CLASS->onPlayerRequest(Ljava/lang/String;)Ljava/lang/String;
                move-result-object p1
            """,
        )

        // endregion

        // region Cache feeder: PlayerResponseModel constructor (p1 = PlayerResponse proto).

        PlayerResponseModelCtorFingerprint.let { fingerprint ->
            val playerResponseType = fingerprint.originalMethod.parameterTypes.first().toString()

            // VideoDetails field of the PlayerResponse: the only PlayerResponse object field the
            // watch-screen channel binder reads (it then reads channelId/author from it).
            val videoDetailsField = WatchChannelBindFingerprint.originalMethod.instructions
                .filter { it.opcode == Opcode.IGET_OBJECT }
                .mapNotNull { it.fieldRef() }
                .filter { it.definingClass == playerResponseType }
                .map { it.toSmali() }
                .distinct()
                .singleOrNull()
                ?: throw PatchException("Could not resolve the VideoDetails field of $playerResponseType")

            val method = fingerprint.method
            val returnIndex = method.instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            // The constructor has exactly one free local (v0), and p1 still holds the proto here.
            method.addInstructions(
                returnIndex,
                """
                    iget-object v0, p1, $videoDetailsField
                    invoke-static { v0 }, $EXTENSION_CLASS->onPlayerResponse(Ljava/lang/Object;)V
                """,
            )
        }

        // endregion

        // region Watch screen: authoritative channel check (kga.b), UI thread.

        WatchChannelBindFingerprint.let { fingerprint ->
            val method = fingerprint.method
            val touchImageViewCall = fingerprint.instructionMatches.last()
            val viewRegister = touchImageViewCall.getInstruction<FiveRegisterInstruction>().registerC
            val returnIndex = touchImageViewCall.index + 1
            if (method.getInstruction(returnIndex).opcode != Opcode.RETURN_VOID) {
                throw PatchException("Expected return-void after the overflow button visibility call")
            }

            // Last ButtonInfo constructor call (video button): arguments are
            // (channelId, videoId, curatorId, ownerChannelId, ownerChannelName, ...).
            val buttonInfoIndex = method.instructions.indexOfLast { instruction ->
                instruction.opcode == Opcode.INVOKE_DIRECT_RANGE &&
                    instruction.methodRef()?.let { ref ->
                        ref.name == "<init>" && ref.parameterTypes.size >= 5 &&
                            ref.parameterTypes[1].toString() == "Ljava/lang/String;" &&
                            ref.parameterTypes[3].toString() == "Ljava/lang/String;" &&
                            ref.parameterTypes[4].toString() == "Landroid/text/Spanned;"
                    } == true
            }
            if (buttonInfoIndex < 0 || buttonInfoIndex > returnIndex) {
                throw PatchException("Could not find the ButtonInfo constructor call")
            }
            val start = method.getInstruction<RegisterRangeInstruction>(buttonInfoIndex).startRegister
            // All arguments before index 5 are objects (one register each); +1 for 'this'.
            val videoIdRegister = start + 2
            val ownerChannelIdRegister = start + 4
            val ownerChannelNameRegister = start + 5

            val registers = listOf(videoIdRegister, ownerChannelIdRegister, ownerChannelNameRegister)
            if (registers.any { it > 15 } || viewRegister > 15) {
                throw PatchException("Watch binder registers out of range: $registers, v$viewRegister")
            }
            for (i in buttonInfoIndex + 1 until returnIndex) {
                val instruction = method.getInstruction(i)
                if (registers.any { instruction.writesRegister(it) }) {
                    throw PatchException("Watch binder register clobbered at index $i")
                }
            }

            method.addInstructions(
                returnIndex,
                "invoke-static { v$viewRegister, v$videoIdRegister, v$ownerChannelIdRegister, " +
                    "v$ownerChannelNameRegister }, $EXTENSION_CLASS->onWatchChannel(" +
                    "Landroid/view/View;Ljava/lang/String;Ljava/lang/String;Ljava/lang/CharSequence;)V",
            )
        }

        // endregion

        // region Feed filtering.

        RecyclerTileAdapterIsSupportedItemFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    invoke-static { p0 }, $EXTENSION_CLASS->isTileAllowed(Ljava/lang/Object;)Z
                    move-result v0
                    if-nez v0, :allowed
                    return v0
                """,
                ExternalLabel("allowed", getInstruction(0)),
            )
        }

        SectionControllerAddAllFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXTENSION_CLASS->filterSectionItems(Ljava/util/Collection;)Ljava/util/Collection;
                move-result-object p1
            """,
        )

        SectionControllerAddFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    invoke-static { p1 }, $EXTENSION_CLASS->isSectionItemAllowed(Ljava/lang/Object;)Z
                    move-result v0
                    if-nez v0, :allowed
                    return-void
                """,
                ExternalLabel("allowed", getInstruction(0)),
            )
        }

        // endregion

        // region "Allow this channel" button: watch screen.

        WatchCurationBinderCtorFingerprint.method.apply {
            val returnIndex = instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            // The last store before return saves the channel curation button (found by
            // parent_curation_header_button and check-cast) in an Object field of the merged class.
            val store = getInstruction(returnIndex - 1)
            if (store.opcode != Opcode.IPUT_OBJECT) {
                throw PatchException("Unexpected watch binder constructor layout")
            }
            val buttonRegister = (store as TwoRegisterInstruction).registerA
            val castToButton = instructions.any { instruction ->
                instruction.opcode == Opcode.CHECK_CAST &&
                    (instruction as OneRegisterInstruction).registerA == buttonRegister &&
                    ((instruction as ReferenceInstruction).reference as TypeReference).type ==
                    "Lcom/google/android/apps/youtube/kids/ui/ParentCurationButton;"
            }
            if (!castToButton) {
                throw PatchException("Watch binder button register v$buttonRegister is not a ParentCurationButton")
            }
            addInstruction(
                returnIndex,
                "invoke-static { p7, v$buttonRegister }, $EXTENSION_CLASS->onWatchViewCreated(" +
                    "Landroid/view/View;Landroid/view/View;)V",
            )
        }

        // endregion

        // region "Allow this channel" button: channel page header.

        C4HeaderBindFingerprint.let { fingerprint ->
            val method = fingerprint.method
            val headerType = fingerprint.originalMethod.parameterTypes.first().toString()
            val literalIndex = fingerprint.instructionMatches.first().index

            fun stringFieldOfHeader(instruction: Instruction) = instruction.fieldRef()?.takeIf {
                instruction.opcode == Opcode.IGET_OBJECT &&
                    it.definingClass == headerType && it.type == "Ljava/lang/String;"
            }

            // Channel id: the header String field passed as ButtonInfo.channelId (read right
            // before the button text literal).
            val channelIdField = (literalIndex downTo 0).firstNotNullOfOrNull {
                stringFieldOfHeader(method.getInstruction(it))
            } ?: throw PatchException("Could not resolve the C4 header channel id field")
            // Channel title: first header String field read (set on the title TextView).
            val titleField = method.instructions.firstNotNullOfOrNull { stringFieldOfHeader(it) }
                ?: throw PatchException("Could not resolve the C4 header title field")
            val rowField = fingerprint.originalClassDef.fields
                .singleOrNull { it.type == "Landroid/widget/LinearLayout;" }
                ?: throw PatchException("Could not resolve the C4 header button row field")

            // Locals are free at method entry (the original code writes them before reading).
            method.addInstructions(
                0,
                """
                    move-object/from16 v0, p1
                    iget-object v1, v0, ${channelIdField.toSmali()}
                    iget-object v2, v0, ${titleField.toSmali()}
                    move-object/from16 v3, p0
                    iget-object v3, v3, ${rowField.toSmali()}
                    invoke-static { v3, v1, v2 }, $EXTENSION_CLASS->onChannelHeaderBound(Landroid/view/View;Ljava/lang/String;Ljava/lang/String;)V
                """,
            )
        }

        // endregion

        // region Play services: don't crash when Google Play services rejects the re-signed app.

        // The GMS client service-broker call (BaseGmsClient.getRemoteService, hjz.x) rethrows
        // SecurityException ("PackageVerificationRslt: not allowed") on the client's handler
        // thread, which kills the app. Route it to the existing RemoteException handler, which
        // logs and reports a failed connection (l(8, null, null, id)) to the client instead.
        GmsClientGetServiceFingerprint.method.apply {
            // SecurityException handler: "move-exception vX; throw vX" (the only such pair).
            val throwIndices = instructions.indices.filter { i ->
                i > 0 && instructions[i].opcode == Opcode.THROW &&
                    instructions[i - 1].opcode == Opcode.MOVE_EXCEPTION &&
                    (instructions[i] as OneRegisterInstruction).registerA ==
                    (instructions[i - 1] as OneRegisterInstruction).registerA
            }
            val throwIndex = throwIndices.singleOrNull()
                ?: throw PatchException("Expected one rethrowing catch handler, found ${throwIndices.size}")
            val exceptionRegister = getInstruction<OneRegisterInstruction>(throwIndex).registerA

            // Start of the RemoteException handler path: the "GmsClient" tag load right before
            // the first "IGmsServiceBroker.getService failed" log message.
            val messageIndex = GmsClientGetServiceFingerprint.instructionMatches.last().index
            val tagIndex = messageIndex - 1
            val tag = getInstruction(tagIndex)
            if (tag.opcode != Opcode.CONST_STRING || tagIndex >= throwIndex) {
                throw PatchException("Unexpected GMS client failure handler layout")
            }
            // The handler only writes v2/v3 and reads the exception from the same register.
            val logCall = getInstruction(messageIndex + 1)
            if ((logCall as? FiveRegisterInstruction)?.registerE != exceptionRegister) {
                throw PatchException("GMS failure handler does not log register v$exceptionRegister")
            }

            replaceInstruction(
                throwIndex,
                "invoke-static { v$exceptionRegister }, $EXTENSION_CLASS->onGmsServiceRejected(Ljava/lang/Throwable;)V",
            )
            addInstructionsWithLabels(
                throwIndex + 1,
                "goto/16 :remote_failure",
                ExternalLabel("remote_failure", getInstruction(tagIndex)),
            )
        }

        // endregion

        // region Settings entry click.

        val preferenceKeyField = ParentSettingsClickFingerprint.let { fingerprint ->
            val method = fingerprint.method
            val keyRead = method.getInstruction(0)
            val keyField = keyRead.fieldRef()
            if (keyRead.opcode != Opcode.IGET_OBJECT || keyField == null ||
                keyField.definingClass != PREFERENCE_CLASS || keyField.type != "Ljava/lang/String;"
            ) {
                throw PatchException("Unexpected preference click method start")
            }
            val keyRegister = (keyRead as TwoRegisterInstruction).registerA

            val stringIndex = fingerprint.instructionMatches.first().index
            val scratchRegister = method.getInstruction<OneRegisterInstruction>(stringIndex).registerA
            val activityRegister = (stringIndex downTo 0).firstNotNullOfOrNull { i ->
                val instruction = method.getInstruction(i)
                if (instruction.opcode == Opcode.IGET_OBJECT &&
                    instruction.fieldRef()?.type == "Landroid/app/Activity;"
                ) {
                    (instruction as TwoRegisterInstruction).registerA
                } else {
                    null
                }
            } ?: throw PatchException("Could not resolve the settings activity register")

            method.addInstructionsWithLabels(
                stringIndex,
                """
                    invoke-static { v$activityRegister, v$keyRegister }, $EXTENSION_CLASS->onSettingsPreferenceClick(Landroid/app/Activity;Ljava/lang/String;)Z
                    move-result v$scratchRegister
                    if-eqz v$scratchRegister, :not_handled
                    return v$scratchRegister
                """,
                ExternalLabel("not_handled", method.getInstruction(stringIndex)),
            )

            keyField
        }

        // endregion

        // region Settings entry: add an "Allowed channels" preference to the parent settings.

        ParentSettingsCreateFingerprint.method.apply {
            val screenField = instructions.firstNotNullOfOrNull { instruction ->
                instruction.fieldRef()?.takeIf {
                    instruction.opcode == Opcode.IGET_OBJECT && it.type == PREFERENCE_SCREEN_CLASS
                }
            } ?: throw PatchException("Could not resolve the PreferenceManager screen field")
            val managerField = instructions.firstNotNullOfOrNull { instruction ->
                instruction.fieldRef()?.takeIf {
                    instruction.opcode == Opcode.IGET_OBJECT && it.type == screenField.definingClass
                }
            } ?: throw PatchException("Could not resolve the fragment PreferenceManager field")

            val preferenceClass = classDefBy(PREFERENCE_CLASS)
            val contextField = preferenceClass.fields
                .singleOrNull { it.type == "Landroid/content/Context;" }
                ?: throw PatchException("Could not resolve the Preference context field")
            val titleField = PreferenceToStringFingerprint.originalMethod.instructions
                .firstNotNullOfOrNull { instruction ->
                    instruction.fieldRef()?.takeIf {
                        instruction.opcode == Opcode.IGET_OBJECT &&
                            it.definingClass == PREFERENCE_CLASS && it.type == "Ljava/lang/CharSequence;"
                    }
                } ?: throw PatchException("Could not resolve the Preference title field")
            val addPreference = PreferenceGroupAddFingerprint.originalMethod
            val setSummary = PreferenceSetSummaryFingerprint.originalMethodOrNull

            // Hand the obfuscated member names to the extension, which builds and adds the
            // preference with reflection. Format (see KidsFilter.settingsMembers):
            // managerClass|managerField|screenClass|screenField|contextField|keyField|titleField|
            // summaryMethod|addMethod (class names in Class.getName format).
            fun FieldReference.javaClassName() = definingClass.toJavaClassName()
            if (preferenceKeyField.definingClass != PREFERENCE_CLASS ||
                contextField.definingClass != PREFERENCE_CLASS ||
                addPreference.definingClass != "Landroidx/preference/PreferenceGroup;"
            ) {
                throw PatchException("Unexpected preference member owners")
            }
            val members = listOf(
                managerField.javaClassName(),
                managerField.name,
                screenField.javaClassName(),
                screenField.name,
                contextField.name,
                preferenceKeyField.name,
                titleField.name,
                setSummary?.name ?: "",
                addPreference.name,
            ).joinToString("|")
            ExtensionSettingsMembersFingerprint.method.addInstructions(
                0,
                """
                    const-string v0, "$members"
                    return-object v0
                """,
            )

            // The last return-void is the target of a branch (:cond_a5a) and the fall-through
            // end of the method. Replace it in place (dexlib keeps the label on the replaced
            // instruction) with a single branch-free static call, then re-add the return.
            // No local registers are used: p0 (the fragment, never reassigned in this method)
            // is passed with a range invoke because it is above v15.
            // Do not use labels inside the injected smali here: the patcher resolved an inner
            // label to a wrong absolute index in the previous version (VerifyError at 0x1F).
            val returnIndex = instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (instructions.any { it.writesRegister(implementation!!.registerCount - 2) }) {
                throw PatchException("Parent settings create method reassigns p0")
            }
            replaceInstruction(
                returnIndex,
                "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onParentSettingsCreated(Ljava/lang/Object;)V",
            )
            addInstruction(returnIndex + 1, "return-void")
        }

        // endregion
    }
}
