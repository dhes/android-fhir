/*
 * Copyright 2024 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package health.hopena.cxca.mng.ui.main

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.FhirEngineConfiguration
import com.google.android.fhir.FhirEngineProvider
import com.google.android.fhir.knowledge.KnowledgeManager
import com.google.android.fhir.workflow.FhirOperator
import com.google.android.fhir.workflow.activity.ActivityFlow
import com.google.android.fhir.workflow.activity.phase.Phase
import com.google.android.fhir.workflow.activity.resource.event.CPGCommunicationEvent
import com.google.android.fhir.workflow.activity.resource.event.CPGEventResource
import com.google.android.fhir.workflow.activity.resource.request.CPGRequestResource
import com.google.android.fhir.workflow.repositories.FhirEngineRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.hl7.fhir.r4.model.Communication
import org.hl7.fhir.r4.model.CommunicationRequest
import org.hl7.fhir.r4.model.Resource
import org.opencds.cqf.fhir.api.Repository

class MainViewModel(private val application: Application) : AndroidViewModel(application) {

  private val fhirEngine: FhirEngine by lazy {
    FhirEngineProvider.init(
      FhirEngineConfiguration(
        enableEncryptionIfSupported = false,
      ),
    )
    FhirEngineProvider.getInstance(application.applicationContext)
  }

  private val repository: Repository by lazy {
    FhirEngineRepository(FhirContext.forR4Cached(), fhirEngine)
  }
  private val enabledPhaseFlow = MutableStateFlow(FlowPhase.INITIALIZE)
  private val activityOptionFlow = MutableStateFlow(CERVICAL_SCREENING)
  private val _progressFlow = MutableStateFlow(false)
  val progressFlow: Flow<Boolean> = _progressFlow
  private var activityHandler: ActivityHandler? = null
  private var proposal: Resource? = null
  private var plan: Resource? = null
  private var order: Resource? = null
  private var perform: Resource? = null

  private val proposalHandler: ProposalCreationHandler by lazy {
    val knowledgeManager =
      KnowledgeManager.create(context = application.applicationContext, inMemory = false)

    ProposalCreationHandler(
      fhirEngine,
      fhirOperator =
        FhirOperator.Builder(application.applicationContext)
          .fhirEngine(fhirEngine)
          .fhirContext(
            FhirContext.forR4Cached(),
          )
          .knowledgeManager(knowledgeManager)
          .build(),
      application.applicationContext,
      knowledgeManager,
    )
  }

  val adapterData =
    combine(activityOptionFlow, enabledPhaseFlow) { configuration, phase ->
        Log.d("MVModel", "phaseFlow configuration: ${configuration.id} phase: $phase")
        val nextPhase = loadChainAndReturnNextPhase()

        // Initialize the activity flow
        if (activityHandler == null) {
          ActivityFlow.of(repository, configuration.patientId).firstOrNull()?.let {
            activityHandler = ActivityHandler(it)
          }
        }
        enabledPhaseFlow.value = nextPhase
        generateData(nextPhase, ::handleOnClick)
      }
      .flowOn(Dispatchers.IO)

  private fun handleOnClick(phase: FlowPhase) {
    Log.d("MVModel", "handleOnClick: $phase")
    viewModelScope.launch(Dispatchers.IO) {
      when (phase) {
        FlowPhase.PROPOSAL -> {
          _progressFlow.value = true
          createProposalPhase()
          _progressFlow.value = false
        }
        FlowPhase.PLAN -> {
          _progressFlow.value = true
          createPlanPhase()
          _progressFlow.value = false
        }
        FlowPhase.ORDER -> {
          _progressFlow.value = true
          createOrderPhase()
          _progressFlow.value = false
        }
        FlowPhase.PERFORM -> {
          _progressFlow.value = true
          createPerformPhase()
          _progressFlow.value = false
        }
        FlowPhase.NONE,
        FlowPhase.INITIALIZE, -> {
          /* No op */
        }
      }
    }
  }

  private suspend fun createProposalPhase() {
    proposalHandler
      .prepareAndInitiateProposal(activityOptionFlow.value)
      .onSuccess {
        activityHandler =
          ActivityHandler(
            ActivityFlow.of(repository, CPGRequestResource.of(it as CommunicationRequest))
              as ActivityFlow<CPGRequestResource<*>, CPGEventResource<*>>,
          )
        onPhaseCreatedSuccess(FlowPhase.PROPOSAL)
      }
      .onFailure { it.printStackTrace() }
  }

  private fun onPhaseCreatedSuccess(phase: FlowPhase) {
    val nextPhase =
      when (phase) {
        FlowPhase.INITIALIZE -> FlowPhase.PROPOSAL
        FlowPhase.PROPOSAL -> FlowPhase.PLAN
        FlowPhase.PLAN -> FlowPhase.ORDER
        FlowPhase.ORDER -> FlowPhase.PERFORM
        FlowPhase.PERFORM -> FlowPhase.NONE
        FlowPhase.NONE -> null
      }
    if (nextPhase != null) enabledPhaseFlow.value = nextPhase
  }

  private suspend fun createPlanPhase() {
    activityHandler!!
      .prepareAndInitiatePlan()
      .onSuccess { onPhaseCreatedSuccess(FlowPhase.PLAN) }
      .onFailure { it.printStackTrace() }
  }

  private suspend fun createOrderPhase() {
    activityHandler!!
      .prepareAndInitiateOrder()
      .onSuccess { onPhaseCreatedSuccess(FlowPhase.ORDER) }
      .onFailure { it.printStackTrace() }
  }

  private suspend fun createPerformPhase() {
    activityHandler!!
      .prepareAndInitiatePerform(
        CPGCommunicationEvent::class.java as Class<CPGEventResource<*>>,
      )
      .onSuccess { onPhaseCreatedSuccess(FlowPhase.PERFORM) }
      .onFailure { it.printStackTrace() }
  }

  private suspend fun loadChainAndReturnNextPhase(): FlowPhase {
    proposal = null
    plan = null
    order = null
    perform = null

    fun setPhase(curPhase: Phase.PhaseName, resource: Resource) {
      if (curPhase == Phase.PhaseName.PERFORM) {
        perform = resource
      } else if (curPhase == Phase.PhaseName.ORDER) {
        order = resource
      } else if (curPhase == Phase.PhaseName.PLAN) {
        plan = resource
      } else if (curPhase == Phase.PhaseName.PROPOSAL) {
        proposal = resource
      }
    }

    fun setPhase(curPhase: Phase) {
      if (curPhase is Phase.EventPhase<*>) {
        setPhase(curPhase.getPhaseName(), curPhase.getEventResource().resource)
      } else {
        setPhase(
          curPhase.getPhaseName(),
          (curPhase as Phase.RequestPhase<*>).getRequestResource().resource,
        )
      }
    }

    activityHandler?.let {
      val curPhase = it.activityFlow.getCurrentPhase()
      setPhase(curPhase)
      it.activityFlow.getPreviousPhases().forEach {
        setPhase(it.getPhaseName(), it.getRequestResource().resource)
      }
    }

    return if (!proposalHandler.checkInstalledDependencies(activityOptionFlow.value)) {
      FlowPhase.INITIALIZE
    } else if (proposal == null) {
      FlowPhase.PROPOSAL
    } else if (plan == null) {
      FlowPhase.PLAN
    } else if (order == null) {
      FlowPhase.ORDER
    } else if (perform == null) {
      FlowPhase.PERFORM
    } else {
      FlowPhase.NONE
    }
  }

  private fun generateData(
    phase: FlowPhase,
    onclick: (phase: FlowPhase) -> Unit,
  ): List<DataModel> {
    val list = mutableListOf<DataModel>()
    list.add(
      DataModel(
        FlowPhase.PROPOSAL,
        getPhaseDetails(proposal),
        phase == FlowPhase.PROPOSAL,
        onclick,
      ),
    )
    list.add(
      DataModel(
        FlowPhase.PLAN,
        getPhaseDetails(plan),
        phase == FlowPhase.PLAN,
        onclick,
      ),
    )
    list.add(
      DataModel(
        FlowPhase.ORDER,
        getPhaseDetails(order),
        phase == FlowPhase.ORDER,
        onclick,
      ),
    )
    list.add(
      DataModel(FlowPhase.PERFORM, getPhaseDetails(perform), phase == FlowPhase.PERFORM, onclick),
    )
    return list
  }

  private fun getPhaseDetails(requestResource: Resource?): String {
    return if (requestResource == null) {
      ""
    } else if (requestResource is CommunicationRequest) {
      val cpgRequestResource = CPGRequestResource.of(requestResource)
      val payload =
        requestResource.payload
          .mapNotNull { it.contentStringType?.value }
          .joinToString("\n  • ", prefix = "  • ")
          .ifBlank { "(no payload)" }

      """
          ID     : ${cpgRequestResource.resourceType}/${cpgRequestResource.logicalId}
          Intent : ${cpgRequestResource.getIntent().code}
          Status : ${cpgRequestResource.getStatusCode()}
          BasedOn: ${cpgRequestResource.getBasedOn()?.reference}

          Recommendation:
$payload
              """
        .trimIndent()
    } else if (requestResource is Communication) {
      val payload =
        requestResource.payload
          .mapNotNull { it.contentStringType?.value }
          .joinToString("\n  • ", prefix = "  • ")
          .ifBlank { "(no payload)" }

      """
          ID     : ${requestResource.resourceType}/${requestResource.logicalId}
          Status : ${requestResource.status?.toCode()}

          Recorded:
$payload
              """
        .trimIndent()
    } else {
      ""
    }
  }

  fun selectFlow(id: Int) {
    if (id == health.hopena.cxca.mng.R.id.menu_order_medication) {
      activityOptionFlow.value = CERVICAL_SCREENING
    }
  }

  fun restartFlow() {
    viewModelScope.launch {
      _progressFlow.value = true
      cleanUp()
      enabledPhaseFlow.value = FlowPhase.PROPOSAL
      _progressFlow.value = false
    }
  }

  fun installDependencies() {
    viewModelScope.launch {
      _progressFlow.value = true
      _installDependencies()
      enabledPhaseFlow.value = FlowPhase.PROPOSAL
      _progressFlow.value = false
    }
  }

  /**
   * Install the dependencies required to generate a CarePlan based on the selected [Configuration].
   */
  private suspend fun _installDependencies() {
    proposalHandler.installDependencies(configuration = activityOptionFlow.value)
  }

  private suspend fun cleanUp() =
    withContext(Dispatchers.IO) {
      proposal?.let { fhirEngine.delete(it.resourceType, it.logicalId) }

      plan?.let { fhirEngine.delete(it.resourceType, it.logicalId) }

      order?.let { fhirEngine.delete(it.resourceType, it.logicalId) }

      perform?.let { fhirEngine.delete(it.resourceType, it.logicalId) }

      proposal = null
      plan = null
      order = null
      perform = null
      activityHandler = null
    }
}

data class Configuration(
  val id: String,
  val description: String,
  val patientId: String,
  val planDefinitionPath: String?,
  val planDefinitionCanonical: String?,
  val activityDefinitionPath: String?,
  val cqlLibraryPath: String?,
  val inputBundlePath: String?,
)

/**
 * Cervical cancer screening configuration. The path fields are interpreted as asset
 * subdirectory names (cql/, pd/, ad/) — `ProposalCreationHandler.installDependencies`
 * loads every file in each directory rather than a single file, so the cervical cascade's
 * 5 Libraries, 4 PlanDefinitions, and 4 ActivityDefinitions are loaded in one pass.
 *
 * The PlanDefinition canonical points at the Screening entry-point; the cascade's other
 * three PlanDefinitions (Triage, Treatment, FollowUp) are loaded into the KnowledgeManager
 * but not the entry point — they fire on patient-view per their own ECA-rule conditions.
 */
val CERVICAL_SCREENING =
  Configuration(
    id = "id_cervical_screening",
    description = "Cervical Cancer Screening (WHO Algorithm 5)",
    patientId = "test-patient-cxca-mng-01",
    planDefinitionPath = "pd",
    planDefinitionCanonical =
      "https://hopenahealth.com/fhir/cervical-cancer-cds/PlanDefinition/CervicalCancerScreening",
    activityDefinitionPath = "ad",
    cqlLibraryPath = "cql",
    inputBundlePath = null,
  )

val Resource.logicalId: String
  get() {
    return this.idElement?.idPart.orEmpty()
  }

enum class FlowPhase {
  INITIALIZE,
  PROPOSAL,
  PLAN,
  ORDER,
  PERFORM,
  NONE,
}
