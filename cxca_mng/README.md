# cxca_mng — Cervical Cancer Screening, Mongolia

Android application module for cervical cancer screening at point of service in Mongolian remote-region outreach contexts. Built on Google Open Health Stack (`engine`, `knowledge`, `workflow`, `workflow-testing`).

Forked from `workflow_demo` on 2026-05-01 as a runnable starting point. The Activity Flow plumbing (KnowledgeManager + FhirOperator + ActivityFlow) is inherited; the Daily Apple knowledge artifacts and the John-Doe-Sr UI are placeholders to be replaced incrementally.

## Architectural commitments

See `dak-authoring-methodology/LANDSCAPE.md` (in the parallel `dak-authoring-methodology` repo) for the cross-portfolio framing. Two commitments shape this module specifically:

- **CDS/eCQM harmonization** — Common CQL libraries are the substrate for both CDS PlanDefinitions (this module) and future eCQM Measures (server-side).
- **ECA-rule trigger on `patient-view`** — clinical recommendations surface when the outreach worker opens a patient's chart (`onResume`), not via background scheduled tasks.

## Replacement roadmap (placeholders → real)

The module currently runs the inherited Daily Apple flow. Replace incrementally:

1. **Knowledge artifacts**: replace `assets/cql/`, `assets/pd/`, `assets/ad/` with the cervical screening Library, PlanDefinition, ActivityDefinition (audited from `cervical-cancer-cds/`).
2. **Patient registration**: replace the John-Doe-Sr import with a real registration flow producing a Patient with phone-UUID + (optional) Mongolia national ID.
3. **UI surface**: replace the Activity Flow pager (PROPOSAL → PLAN → ORDER → PERFORM card carousel) with a clinician-oriented patient-detail screen + a "due-this-week" dashboard that runs the same ECA in list scope.
4. **Sync**: wire to a HAPI server (basic-auth `Authenticator` for the private deployment).

## Status

Stub. First milestone: build and launch with placeholder content under the new namespace.
