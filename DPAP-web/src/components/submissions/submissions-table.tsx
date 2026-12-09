import Link from "next/link";
import { lang } from "next/root-params";
import { routes } from "@/config/routes";
import { listSubmissions } from "@/lib/api/submissions";
import { getServerAuthToken } from "@/lib/auth/session";
import { getDictionary } from "@/i18n/dictionary";
import { resolveLocale } from "@/i18n/config";
import { format } from "@/i18n/format";
import { getDistrict } from "@/lib/domain/location";
import { formatDate } from "@/lib/utils/format-date";
import { StatusBadge } from "@/components/submissions/status-badge";
import type { SearchParams } from "@/lib/actors/filter-params";

const PAGE_SIZE = 50;
const PAGE_PARAM = "pagina";

/**
 * Server component: lists submissions newest-first, paginated. Reads the page
 * number from the URL (`?pagina=`) so no interview is hidden behind a fixed
 * window — a bulk import creates hundreds/thousands of rows. Rendered inside a
 * <Suspense> boundary (reads the session token + the request's searchParams);
 * failures bubble to the segment error boundary.
 */
export async function SubmissionsTable({
  searchParams,
}: {
  searchParams?: Promise<SearchParams>;
}) {
  const sp = searchParams ? await searchParams : {};
  const rawPage = Array.isArray(sp[PAGE_PARAM]) ? sp[PAGE_PARAM][0] : sp[PAGE_PARAM];
  const page = Math.max(1, Number.parseInt(rawPage ?? "1", 10) || 1);

  const token = await getServerAuthToken();
  const [result, dict, locale] = await Promise.all([
    listSubmissions({ page, pageSize: PAGE_SIZE }, { token }),
    getDictionary(),
    resolveLocale(await lang()),
  ]);
  const t = dict.submissions;
  const { items, total } = result;

  if (total === 0) {
    return (
      <p className="rounded-lg border border-black/10 bg-white p-6 text-sm text-zinc-500 dark:border-white/15 dark:bg-zinc-900">
        {t.empty}
      </p>
    );
  }

  const lastPage = Math.max(1, Math.ceil(total / PAGE_SIZE));
  const pageHref = (p: number) => {
    const params = new URLSearchParams();
    if (p > 1) params.set(PAGE_PARAM, String(p));
    const qs = params.toString();
    return qs ? `${routes.submissions(locale)}?${qs}` : routes.submissions(locale);
  };
  const pageLink = "rounded-md border border-black/15 px-3 py-1.5 text-sm font-medium dark:border-white/20";
  const pageLinkDisabled = "pointer-events-none opacity-40";

  return (
    <div className="space-y-3">
      <div className="overflow-x-auto rounded-lg border border-black/10 bg-white dark:border-white/15 dark:bg-zinc-900">
        <table className="w-full text-sm">
          <thead className="border-b border-black/10 text-left text-zinc-500 dark:border-white/15">
            <tr>
              <th className="px-4 py-3 font-medium">{t.columns.number}</th>
              <th className="px-4 py-3 font-medium">{t.columns.actor}</th>
              <th className="px-4 py-3 font-medium">{t.columns.status}</th>
              <th className="px-4 py-3 font-medium">{t.columns.district}</th>
              <th className="px-4 py-3 font-medium">{t.columns.updated}</th>
            </tr>
          </thead>
          <tbody>
            {items.map((s) => (
              <tr key={s.id} className="border-b border-black/5 last:border-0 dark:border-white/10">
                <td className="px-4 py-3 tabular-nums text-zinc-500">
                  {s.questionnaireNumber ?? "—"}
                </td>
                <td className="px-4 py-3">
                  <Link
                    href={routes.submissionDetail(locale, s.id)}
                    className="font-medium text-emerald-700 hover:underline dark:text-emerald-400"
                  >
                    {s.actorName || t.detailTitle}
                  </Link>
                </td>
                <td className="px-4 py-3">
                  <StatusBadge status={s.status} label={t.status[s.status]} />
                </td>
                <td className="px-4 py-3">
                  {s.districtCode ? getDistrict(s.districtCode)?.name ?? s.districtCode : "—"}
                </td>
                <td className="px-4 py-3 text-zinc-500">{formatDate(s.updatedAt, locale)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="flex items-center justify-between gap-3">
        <p className="text-xs text-zinc-500 dark:text-zinc-400">
          {format(dict.common.pagination.summary, {
            from: (page - 1) * PAGE_SIZE + 1,
            to: Math.min(page * PAGE_SIZE, total),
            total,
          })}
        </p>
        {lastPage > 1 ? (
          <div className="flex items-center gap-2">
            <Link
              href={pageHref(page - 1)}
              aria-disabled={page <= 1}
              className={`${pageLink} ${page <= 1 ? pageLinkDisabled : ""}`}
            >
              {dict.common.actions.previous}
            </Link>
            <Link
              href={pageHref(page + 1)}
              aria-disabled={page >= lastPage}
              className={`${pageLink} ${page >= lastPage ? pageLinkDisabled : ""}`}
            >
              {dict.common.actions.next}
            </Link>
          </div>
        ) : null}
      </div>
    </div>
  );
}
