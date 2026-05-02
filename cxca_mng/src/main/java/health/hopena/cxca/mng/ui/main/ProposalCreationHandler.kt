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

import android.content.Context
import android.util.Log
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.knowledge.KnowledgeManager
import com.google.android.fhir.workflow.FhirOperator
import health.hopena.cxca.mng.helper.ResourceLoader
import java.io.File
import java.util.Calendar
import java.util.GregorianCalendar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.hl7.fhir.r4.model.CanonicalType
import org.hl7.fhir.r4.model.CarePlan
import org.hl7.fhir.r4.model.CommunicationRequest
import org.hl7.fhir.r4.model.Enumerations
import org.hl7.fhir.r4.model.HumanName
import org.hl7.fhir.r4.model.MetadataResource
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.Resource
import org.hl7.fhir.r4.model.StringType

class ProposalCreationHandler(
  private val fhirEngine: FhirEngine,
  private val fhirOperator: FhirOperator,
  private val applicationContext: Context,
  private val knowledgeManager: KnowledgeManager,
) {

  suspend fun checkInstalledDependencies(configuration: Configuration): Boolean {
    return configuration.planDefinitionCanonical?.let { knowledgeManager.loadResources(it).any() }
      ?: false
  }

  suspend fun installDependencies(configuration: Configuration) {
    withContext(Dispatchers.IO) {
      val patient =
        Patient().apply {
          id = configuration.patientId
          addName(
            HumanName().apply {
              addGiven("Aldarmaa")
              family = "Batjargal"
            },
          )
          gender = Enumerations.AdministrativeGender.FEMALE
          active = true
          // 35-year-old woman, in primary screening age range (30-49) per WHO Algo 5.
          birthDate = GregorianCalendar(1991, Calendar.JUNE, 15).time
        }

      importToFhirEngine(patient)

      val loader = ResourceLoader(androidContext = applicationContext)

      // Load all knowledge artifacts from the three asset subdirectories. The
      // Configuration.cqlLibraryPath / planDefinitionPath / activityDefinitionPath
      // fields are kept for compatibility but interpreted as directory names rather
      // than single files. This lets the cervical screening cascade (5 Libraries,
      // 4 PlanDefinitions, 4 ActivityDefinitions) be loaded without enumerating each.
      loadDirectory(loader, configuration.cqlLibraryPath ?: "cql")
      loadDirectory(loader, configuration.planDefinitionPath ?: "pd")
      loadDirectory(loader, configuration.activityDefinitionPath ?: "ad")

      configuration.inputBundlePath?.let { loader.loadFile(it, ::importToFhirEngine) }
    }
  }

  private suspend fun loadDirectory(loader: ResourceLoader, dir: String) {
    applicationContext.assets.list(dir)?.forEach { fileName ->
      loader.loadFile("$dir/$fileName", ::installToIgManager)
    }
  }

  suspend fun prepareAndInitiateProposal(configuration: Configuration): Result<Resource> {
    val proposal = generateProposal(configuration)
    Log.d("TAG", "createProposalPhase: $proposal")
    proposal?.let { fhirEngine.create(proposal) }
      ?: return Result.failure(Exception("CommunicationRequest not created."))
    return Result.success(proposal)
  }

  private suspend fun generateProposal(configuration: Configuration): Resource? =
    withContext(Dispatchers.IO) {
      val carePlan =
        fhirOperator.generateCarePlan(
          planDefinitionCanonical = CanonicalType(configuration.planDefinitionCanonical),
          subject = "Patient/${configuration.patientId}",
        )

      if (carePlan !is CarePlan) return@withContext null

      carePlan.contained.forEach {
        if (it is CommunicationRequest) {
          // CommunicationRequest has no native `intent` field in FHIR R4.
          // OHS's CPGCommunicationRequest reads intent from the
          // `request-intent` extension; the cqf-fhir PlanDefinition.$apply
          // engine does not translate ActivityDefinition.intent into this
          // extension when producing a CommunicationRequest, so we add it
          // here to satisfy the ActivityFlow constructor.
          if (!it.hasExtension(REQUEST_INTENT_EXTENSION_URL)) {
            it.addExtension(REQUEST_INTENT_EXTENSION_URL, StringType("proposal"))
          }
          return@withContext it as Resource
        }
      }
      return@withContext null
    }

  companion object {
    private const val REQUEST_INTENT_EXTENSION_URL =
      "http://hl7.org/fhir/StructureDefinition/request-intent"
  }

  private suspend fun importToFhirEngine(resource: Resource) {
    fhirEngine.create(resource)
    Log.i("TAG", "importToFhirEngine: ${resource.id}")
  }

  private suspend fun installToIgManager(resource: Resource) {
    try {
      knowledgeManager.index(writeToFile(resource))
      Log.d("TAG", "installToIgManager: ${resource.id}")
    } catch (e: Exception) {
      e.printStackTrace()
    }
  }

  private fun writeToFile(resource: Resource): File {
    val fileName =
      if (resource is MetadataResource && resource.name != null) {
        if (resource.version != null) {
          resource.name + "-" + resource.version
        } else {
          resource.name
        }
      } else {
        resource.idElement.toString()
      }
    return File(applicationContext.filesDir, fileName).apply {
      this.parentFile?.mkdirs()
      writeText(FhirContext.forR4Cached().newJsonParser().encodeResourceToString(resource))
    }
  }
}
