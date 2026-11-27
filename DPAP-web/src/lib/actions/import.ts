"use server";

/**
 * Bulk-import Server Action. A file upload from the client posts here; this
 * re-verifies the session + `import:submissions` authorization server-side,
 * then forwards the workbook to the backend `POST /submissions/import` with the
 * bearer token (the httpOnly cookie can't reach a client-side fetch). The
 * backend is the real authority — it re-validates and creates the drafts.
 */

import { revalidatePath } from "next/cache";
import { getActiveSession } from "@/lib/auth/session";
import { can } from "@/lib/auth/permissions";
import { appConfig } from "@/config/app.config";
import { routes } from "@/config/routes";
import { defaultLocale, isLocale } from "@/i18n/config";
import type { ImportResult } from "@/lib/api/types";

export type ImportActionResult =
  | { ok: true; result: ImportResult }
  | { ok: false; code: "FORBIDDEN" | "NO_FILE" | "ERROR" };

export async function importSubmissionsAction(formData: FormData): Promise<ImportActionResult> {
  const session = await getActiveSession();
  if (!session || !can(session.user.role, "import:submissions")) {
    return { ok: false, code: "FORBIDDEN" };
  }

  const file = formData.get("file");
  if (!(file instanceof File) || file.size === 0) {
    return { ok: false, code: "NO_FILE" };
  }

  const langRaw = formData.get("lang");
  const locale = typeof langRaw === "string" && isLocale(langRaw) ? langRaw : defaultLocale;

  const body = new FormData();
  body.set("file", file, file.name || "import.xlsx");

  const base = appConfig.api.baseUrl.replace(/\/$/, "");
  try {
    const res = await fetch(`${base}/submissions/import`, {
      method: "POST",
      headers: { Authorization: `Bearer ${session.apiToken}` },
      body,
      cache: "no-store",
    });
    if (!res.ok) {
      return { ok: false, code: "ERROR" };
    }
    const result = (await res.json()) as ImportResult;
    if (result.created > 0) {
      // New drafts appear in the interview list and conformance queue.
      revalidatePath(routes.submissions(locale));
      revalidatePath(routes.conformance(locale));
    }
    return { ok: true, result };
  } catch {
    return { ok: false, code: "ERROR" };
  }
}
