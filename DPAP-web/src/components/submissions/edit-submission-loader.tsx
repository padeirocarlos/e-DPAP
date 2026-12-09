import Link from "next/link";
import { lang } from "next/root-params";
import { notFound } from "next/navigation";
import { routes } from "@/config/routes";
import { getSubmission } from "@/lib/api/submissions";
import { getServerAuthToken } from "@/lib/auth/session";
import { getDictionary } from "@/i18n/dictionary";
import { resolveLocale } from "@/i18n/config";
import { ApiError } from "@/lib/api/http";
import { PageHeader } from "@/components/ui/page-header";
import { EditSubmission } from "@/components/submissions/edit-submission";
import type { Answers } from "@/form/use-form";

/**
 * Server loader for editing an interview: fetches the submission and renders the
 * capture form pre-filled, but only for a correctable status (DRAFT / RETURNED).
 * For any other status it shows a notice instead of the form — editing an
 * interview already in review or published would bypass the workflow (the
 * backend enforces the same rule).
 */
export async function EditSubmissionLoader({ params }: { params: Promise<{ id: string }> }) {
  const { id } = await params;
  const token = await getServerAuthToken();
  const [dict, locale] = await Promise.all([getDictionary(), resolveLocale(await lang())]);
  const t = dict.submissions;

  let submission;
  try {
    submission = await getSubmission(id, { token });
  } catch (err) {
    if (err instanceof ApiError && err.code === "NOT_FOUND") notFound();
    throw err;
  }

  const editable = submission.status === "DRAFT" || submission.status === "RETURNED";
  const title = submission.questionnaireNumber != null
    ? `${t.editTitle} #${submission.questionnaireNumber}`
    : t.editTitle;

  if (!editable) {
    return (
      <>
        <PageHeader title={title} subtitle={submission.actorName ?? undefined} />
        <div className="rounded-xl border border-amber-500/40 bg-amber-50 p-4 dark:bg-amber-950/30">
          <p className="text-sm text-amber-800 dark:text-amber-200">{t.notEditable}</p>
          <Link
            href={routes.submissionDetail(locale, id)}
            className="mt-3 inline-block rounded-md border border-black/15 px-4 py-2 text-sm font-medium dark:border-white/20"
          >
            {t.back}
          </Link>
        </div>
      </>
    );
  }

  return (
    <>
      <PageHeader title={title} subtitle={submission.actorName ?? undefined} />
      <EditSubmission
        id={submission.id}
        version={submission.version}
        initialAnswers={submission.answers as Answers}
      />
    </>
  );
}
