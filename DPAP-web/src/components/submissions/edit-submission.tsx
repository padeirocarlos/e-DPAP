"use client";

/**
 * Schema-driven editing of an existing interview's answers — the
 * return-for-correction path (FR-QC-3). Only reachable for a DRAFT or RETURNED
 * submission (gated server-side in the loader and re-checked by the backend).
 * Reuses the shared Questionnaire renderer pre-filled with the saved answers;
 * saving calls the update Server Action and returns to the detail view, where
 * the reviewer/enumerator re-submits. The backend re-validates and, on submit,
 * re-runs QC.
 */

import { useState } from "react";
import { useRouter } from "next/navigation";
import { useDictionary, useLocale } from "@/i18n/provider";
import { routes } from "@/config/routes";
import { useForm } from "@/form/use-form";
import { Questionnaire } from "@/form/form-ui";
import { updateSubmissionAction } from "@/lib/actions/submissions";
import type { Answers } from "@/form/use-form";

export function EditSubmission({
  id,
  version,
  initialAnswers,
}: {
  id: string;
  version: number;
  initialAnswers: Answers;
}) {
  const dict = useDictionary();
  const locale = useLocale();
  const router = useRouter();
  const form = useForm(initialAnswers);
  const [step, setStep] = useState(0);
  const [attempted, setAttempted] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const save = async () => {
    setAttempted(true);
    setError(null);
    setBusy(true);
    const res = await updateSubmissionAction(id, form.answers, version);
    setBusy(false);
    if (res.ok) {
      router.push(routes.submissionDetail(locale, res.id));
      router.refresh();
    } else if (res.code === "STALE") {
      setError(dict.submissions.staleError);
    } else {
      setError(res.message ?? dict.submissions.updateError);
    }
  };

  return (
    <div className="mx-auto max-w-2xl">
      <div className="mb-3 flex items-center justify-end gap-2">
        <button
          type="button"
          onClick={() => router.push(routes.submissionDetail(locale, id))}
          className="rounded-lg px-3 py-1.5 text-sm text-zinc-500 hover:text-zinc-900 dark:hover:text-white"
        >
          {dict.common.actions.cancel}
        </button>
      </div>

      <Questionnaire
        form={form}
        labels={dict.form}
        step={step}
        onStepChange={setStep}
        onSubmit={save}
        footer={
          <>
            {busy ? <p className="text-sm text-zinc-500">{dict.common.states.saving}</p> : null}
            {error ? (
              <div className="mt-2 rounded-lg border border-red-500/40 bg-red-50 p-3 dark:bg-red-950/30">
                <p className="text-sm font-medium text-red-700 dark:text-red-300">{error}</p>
                {attempted && form.errors.length > 0 ? (
                  <ul className="mt-1 list-disc pl-5 text-xs text-red-700 dark:text-red-300">
                    {form.errors.slice(0, 6).map((e) => (
                      <li key={e.var}>{e.message_pt}</li>
                    ))}
                  </ul>
                ) : null}
              </div>
            ) : null}
          </>
        }
      />
    </div>
  );
}
