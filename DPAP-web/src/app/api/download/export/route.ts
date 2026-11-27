/**
 * Export download proxy for GeoJSON/KML and the data dictionary (BRD FR-EXP).
 * Like the actors proxy, it attaches the session bearer token server-side and
 * streams the backend's bytes (a download can't carry the httpOnly cookie).
 * `kind=geo` → backend `/actors/export`; `kind=dictionary` → `/form/dictionary`;
 * `kind=import-template` → `/form/import-template` (the Excel bulk-import model).
 */

import { NextResponse, type NextRequest } from "next/server";
import { connection } from "next/server";
import { appConfig } from "@/config/app.config";
import { getActiveSession } from "@/lib/auth/session";
import { can } from "@/lib/auth/permissions";
import { routes, REPORT_ERROR_PARAM } from "@/config/routes";
import { defaultLocale, isLocale } from "@/i18n/config";

export async function GET(request: NextRequest) {
  await connection();

  const sp = request.nextUrl.searchParams;
  const langParam = sp.get("lang");
  const locale = langParam && isLocale(langParam) ? langParam : defaultLocale;
  const kindParam = sp.get("kind");
  const kind =
    kindParam === "dictionary"
      ? "dictionary"
      : kindParam === "import-template"
        ? "import-template"
        : "geo";

  // The import template belongs to the import page; other exports to reports.
  const errorBase =
    kind === "import-template" ? routes.importSubmissions(locale) : routes.reports(locale);
  const failure = (reason: "formato" | "exportacao") =>
    NextResponse.redirect(
      new URL(`${errorBase}?${REPORT_ERROR_PARAM}=${reason}`, request.nextUrl.origin),
    );

  const session = await getActiveSession();
  if (!session) return NextResponse.redirect(new URL(routes.login(locale), request.nextUrl.origin));
  const permission = kind === "import-template" ? "import:submissions" : "reports:read";
  if (!can(session.user.role, permission)) return failure("exportacao");

  const endpoint =
    kind === "dictionary"
      ? "/form/dictionary"
      : kind === "import-template"
        ? "/form/import-template"
        : "/actors/export";
  const base = appConfig.api.baseUrl.replace(/\/$/, "");
  const upstream = new URL(`${base}${endpoint}`);
  const format = sp.get("format");
  if (format && kind !== "import-template") upstream.searchParams.set("format", format);
  if (kind === "geo" && sp.get("anonymised") === "true") {
    upstream.searchParams.set("anonymised", "true");
  }

  let response: Response;
  try {
    response = await fetch(upstream, {
      headers: { Authorization: `Bearer ${session.apiToken}` },
      cache: "no-store",
    });
  } catch {
    return failure("exportacao");
  }
  if (!response.ok) return failure(response.status === 501 ? "formato" : "exportacao");

  const headers = new Headers();
  headers.set("Content-Type", response.headers.get("Content-Type") ?? "application/octet-stream");
  headers.set("Content-Disposition", response.headers.get("Content-Disposition") ?? 'attachment; filename="export"');
  return new NextResponse(response.body, { status: 200, headers });
}
