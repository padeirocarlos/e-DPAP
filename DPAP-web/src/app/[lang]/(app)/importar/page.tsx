import type { Metadata } from "next";
import { Suspense } from "react";
import { getDictionary } from "@/i18n/dictionary";
import { PageHeader } from "@/components/ui/page-header";
import { Loading } from "@/components/ui/loading";
import { RequirePermission } from "@/components/auth/require-permission";
import { ImportPanel } from "@/components/import/import-panel";
import { REPORT_ERROR_PARAM } from "@/config/routes";

export async function generateMetadata(): Promise<Metadata> {
  const dict = await getDictionary();
  return { title: dict.importSubmissions.title };
}

/**
 * Bulk import of questionnaires from an Excel workbook. Gated to office roles
 * (Supervisor / Data Manager / Sys Admin); the backend re-verifies. The `erro`
 * query param flags a failed template download (set by the download proxy).
 */
export default async function ImportPage({
  searchParams,
}: {
  searchParams: Promise<Record<string, string | string[] | undefined>>;
}) {
  const dict = await getDictionary();
  const sp = await searchParams;
  const downloadError = typeof sp[REPORT_ERROR_PARAM] === "string";

  return (
    <>
      <PageHeader title={dict.importSubmissions.title} subtitle={dict.importSubmissions.subtitle} />
      <Suspense fallback={<Loading label={dict.common.states.loading} />}>
        <RequirePermission permission="import:submissions">
          <ImportPanel downloadError={downloadError} />
        </RequirePermission>
      </Suspense>
    </>
  );
}
