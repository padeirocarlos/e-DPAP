/**
 * Mock single-submission endpoint (DEV-ONLY): fetch by id; edit answers (PUT).
 */

import { NextResponse, type NextRequest } from "next/server";
import { MOCK_ENABLED, notFound, unauthorized, hasBearer } from "@/lib/mock/http";
import { getSubmission, updateSubmission } from "@/lib/mock/submissions-store";

type Ctx = { params: Promise<{ id: string }> };

export async function GET(request: NextRequest, { params }: Ctx) {
  if (!MOCK_ENABLED) return notFound();
  if (!hasBearer(request)) return unauthorized();

  const { id } = await params;
  const submission = getSubmission(id);
  if (!submission) return notFound();
  return NextResponse.json(submission);
}

export async function PUT(request: NextRequest, { params }: Ctx) {
  if (!MOCK_ENABLED) return notFound();
  if (!hasBearer(request)) return unauthorized();

  const { id } = await params;
  const body = (await request.json()) as { answers?: Record<string, unknown>; version?: number };
  const res = updateSubmission(id, body.answers ?? {}, body.version);
  if (!res.ok) {
    return res.code === "NOT_FOUND"
      ? notFound()
      : NextResponse.json({ message: "Não editável", code: "CONFLICT" }, { status: 409 });
  }
  return NextResponse.json(res.submission);
}
