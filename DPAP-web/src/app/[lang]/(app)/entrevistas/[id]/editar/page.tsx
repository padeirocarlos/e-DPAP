import type { Metadata } from "next";
import { Suspense } from "react";
import { getDictionary } from "@/i18n/dictionary";
import { Loading } from "@/components/ui/loading";
import { RequirePermission } from "@/components/auth/require-permission";
import { EditSubmissionLoader } from "@/components/submissions/edit-submission-loader";

export async function generateMetadata(): Promise<Metadata> {
  const dict = await getDictionary();
  return { title: dict.submissions.editTitle };
}

export default async function EditSubmissionPage({
  params,
}: {
  params: Promise<{ lang: string; id: string }>;
}) {
  const dict = await getDictionary();

  return (
    <Suspense fallback={<Loading label={dict.common.states.loading} />}>
      <RequirePermission permission="actors:write">
        <EditSubmissionLoader params={params} />
      </RequirePermission>
    </Suspense>
  );
}
