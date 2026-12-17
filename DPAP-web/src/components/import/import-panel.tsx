"use client";

/**
 * Bulk-import workspace (client). Two steps: download the schema-generated
 * Excel template (a plain navigation to the token-forwarding proxy), then
 * upload a filled workbook to the token-forwarding upload proxy
 * (`/api/upload/import`, a Route Handler — NOT a Server Action, so the workbook
 * is not capped by the 1 MB Server Action body limit) and show the
 * per-interview result. All copy comes from the dictionary.
 */

import { useRef, useState, useTransition } from "react";
import { useRouter } from "next/navigation";
import { useDictionary, useLocale } from "@/i18n/provider";
import { format } from "@/i18n/format";
import { importTemplateUrl } from "@/config/routes";
import type { ImportResult } from "@/lib/api/types";

export function ImportPanel({ downloadError }: { downloadError?: boolean }) {
  const dict = useDictionary();
  const t = dict.importSubmissions;
  const locale = useLocale();
  const router = useRouter();

  const [pending, startTransition] = useTransition();
  const [result, setResult] = useState<ImportResult | null>(null);
  const [error, setError] = useState<string | null>(downloadError ? t.downloadError : null);
  const [fileName, setFileName] = useState<string | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  const onSubmit = (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const file = inputRef.current?.files?.[0];
    if (!file) {
      setError(t.noFile);
      return;
    }
    setError(null);
    setResult(null);
    const data = new FormData();
    data.set("file", file);
    startTransition(async () => {
      try {
        const res = await fetch("/api/upload/import", { method: "POST", body: data });
        if (res.ok) {
          setResult((await res.json()) as ImportResult);
          // New submissions appear in the interview list and conformance queue.
          router.refresh();
          return;
        }
        if (res.status === 403) setError(t.forbidden);
        else if (res.status === 400) setError(t.noFile);
        else if (res.status === 413) setError(t.tooLarge);
        else setError(t.uploadError);
      } catch {
        setError(t.uploadError);
      }
    });
  };

  const card = "rounded-xl border border-black/10 bg-white p-5 dark:border-white/15 dark:bg-zinc-900";

  return (
    <div className="space-y-4">
      {error ? (
        <p role="alert" className="rounded-lg bg-flag-red/10 px-4 py-3 text-sm text-flag-red">
          {error}
        </p>
      ) : null}

      <section className={card}>
        <h2 className="text-base font-semibold">{t.step1Title}</h2>
        <p className="mt-1 text-sm text-zinc-500 dark:text-zinc-400">{t.step1Hint}</p>
        <a
          href={importTemplateUrl(locale)}
          className="mt-3 inline-flex items-center rounded-lg bg-emerald-700 px-4 py-2 text-sm font-medium text-white hover:bg-emerald-800"
        >
          {t.download}
        </a>
      </section>

      <section className={card}>
        <h2 className="text-base font-semibold">{t.step2Title}</h2>
        <p className="mt-1 text-sm text-zinc-500 dark:text-zinc-400">{t.step2Hint}</p>
        <form onSubmit={onSubmit} className="mt-3 flex flex-wrap items-center gap-3">
          <label className="inline-flex cursor-pointer items-center rounded-lg border border-black/15 px-4 py-2 text-sm font-medium hover:bg-black/5 dark:border-white/20 dark:hover:bg-white/10">
            {t.choose}
            <input
              ref={inputRef}
              type="file"
              name="file"
              accept=".xlsx,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
              className="sr-only"
              onChange={(e) => setFileName(e.target.files?.[0]?.name ?? null)}
            />
          </label>
          {fileName ? <span className="text-sm text-zinc-500 dark:text-zinc-400">{fileName}</span> : null}
          <button
            type="submit"
            disabled={pending}
            className="rounded-lg bg-emerald-700 px-4 py-2 text-sm font-medium text-white hover:bg-emerald-800 disabled:opacity-50"
          >
            {pending ? t.importing : t.submit}
          </button>
        </form>
      </section>

      <section className={card}>
        <h2 className="text-base font-semibold">{t.howToTitle}</h2>
        <ul className="mt-2 list-disc space-y-1 pl-5 text-sm text-zinc-600 dark:text-zinc-300">
          <li>{t.how.ref}</li>
          <li>{t.how.dropdowns}</li>
          <li>{t.how.multi}</li>
          <li>{t.how.special}</li>
          <li>{t.how.modules}</li>
          <li>{t.how.gps}</li>
          <li>{t.how.draft}</li>
        </ul>
      </section>

      {result ? <ImportResultView result={result} /> : null}
    </div>
  );
}

function ImportResultView({ result }: { result: ImportResult }) {
  const dict = useDictionary();
  const t = dict.importSubmissions;

  const badge = (status: string) => {
    if (status === "CREATED") {
      return { label: t.createdBadge, cls: "bg-emerald-700/10 text-emerald-700 dark:text-emerald-400" };
    }
    if (status === "UPDATED") {
      return { label: t.updatedBadge, cls: "bg-sky-500/15 text-sky-700 dark:text-sky-300" };
    }
    if (status === "REJECTED") {
      return { label: t.rejectedBadge, cls: "bg-flag-red/10 text-flag-red" };
    }
    return { label: t.infoBadge, cls: "bg-flag-gold/20 text-flag-black dark:text-flag-gold" };
  };

  return (
    <section className="rounded-xl border border-black/10 bg-white p-5 dark:border-white/15 dark:bg-zinc-900">
      <h2 className="text-base font-semibold">{t.resultTitle}</h2>
      <p className="mt-1 text-sm text-zinc-500 dark:text-zinc-400">
        {format(t.summary, {
          created: result.created,
          updated: result.updated,
          rejected: result.rejected,
          total: result.total,
        })}
      </p>
      {result.updated > 0 ? (
        <p className="mt-1 text-xs text-sky-700 dark:text-sky-300">{t.updatedNote}</p>
      ) : null}
      <div className="mt-3 overflow-x-auto">
        <table className="w-full text-sm">
          <thead>
            <tr className="border-b border-black/10 text-left text-xs text-zinc-500 dark:border-white/15 dark:text-zinc-400">
              <th className="py-2 pr-4 font-medium">{t.columns.ref}</th>
              <th className="py-2 pr-4 font-medium">{t.columns.status}</th>
              <th className="py-2 font-medium">{t.columns.detail}</th>
            </tr>
          </thead>
          <tbody>
            {result.rows.map((row, i) => {
              const b = badge(row.status);
              return (
                <tr key={`${row.ref}-${i}`} className="border-b border-black/5 align-top dark:border-white/10">
                  <td className="py-2 pr-4 font-medium">{row.ref}</td>
                  <td className="py-2 pr-4">
                    <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${b.cls}`}>
                      {b.label}
                    </span>
                  </td>
                  <td className="py-2">
                    {row.errors.length > 0 ? (
                      <div className="text-flag-red">
                        <span className="text-xs font-medium">{t.errorsLabel}</span>
                        <ul className="list-disc pl-5">
                          {row.errors.map((m, j) => (
                            <li key={j}>{m}</li>
                          ))}
                        </ul>
                      </div>
                    ) : null}
                    {row.warnings.length > 0 ? (
                      <div className="text-zinc-600 dark:text-zinc-300">
                        <span className="text-xs font-medium">{t.warningsLabel}</span>
                        <ul className="list-disc pl-5">
                          {row.warnings.map((m, j) => (
                            <li key={j}>{m}</li>
                          ))}
                        </ul>
                      </div>
                    ) : null}
                    {row.errors.length === 0 && row.warnings.length === 0 ? (
                      <span className="text-zinc-400">—</span>
                    ) : null}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </section>
  );
}
