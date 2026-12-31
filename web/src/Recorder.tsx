import { useState } from 'react';
import { post, type Hit } from './engine';
import type { Recording, Comparison } from './engine';

function Snapshot({ value }: { value: Recording }) {
  const stats = value.statistics;
  return (
    <div className="version">
      <b>
        {new Date(value.capturedAtMillis).toLocaleTimeString()} ·{' '}
        {value.result.status}
      </b>
      <div>
        {Object.entries(value.versions).map(([shard, v]) => (
          <span
            key={shard}
            title={
              'Visible on worker since ' +
              new Date(v.visibleSinceMillis).toLocaleString()
            }
          >
            S{shard} / g{v.generation}
            {v.source === 'replica' ? ' replica' : ''}
          </span>
        ))}
        {value.result.missingShards.map((id) => (
          <span key={id}>S{id} missing</span>
        ))}
      </div>
      <div>
        {stats.documents} documents · {stats.totalLength} tokens
      </div>
      <div>
        Document frequency{' '}
        {Object.entries(stats.documentFrequencies)
          .map(([term, df]) => term + ' × ' + df)
          .join(', ') || '—'}
      </div>
    </div>
  );
}

export function Recorder({
  recording,
  comparison,
  replay,
  busy,
}: {
  recording: Recording;
  comparison: Comparison | null;
  replay: () => Promise<void>;
  busy: boolean;
}) {
  return (
    <section className="recorder" aria-label="Search flight recorder">
      <div className="recorder-head">
        <b>Flight recorder</b>
        <button disabled={busy} onClick={() => void replay()}>
          Compare with live
        </button>
      </div>
      <p>
        Pages pinned for “{recording.query}” until{' '}
        {new Date(recording.expiresAtMillis).toLocaleTimeString()} or earlier
        eviction. Run search again to refresh.
      </p>
      <div className="versions">
        <Snapshot value={recording} />
        {comparison && <Snapshot value={comparison.after} />}
      </div>
      <HybridPanel key={recording.token} query={recording.query} />
      {comparison && (
        <div aria-live="polite">
          {comparison.after.result.status === 'FAILED' ? (
            <p>Live search failed. Your saved pages are still available.</p>
          ) : (
            <>
              <p>
                <b>Top 10</b> · {comparison.overlap} shared ·{' '}
                {comparison.samePositions} in the same position
              </p>
              {comparison.changes.map((change) => (
                <details key={change.id}>
                  <summary>
                    Doc {change.id} · #{change.before?.rank ?? '—'} → #
                    {change.after?.rank ?? '—'} ·{' '}
                    {change.factors
                      .map((f) => f.toLowerCase().replaceAll('_', ' '))
                      .join(', ')}
                  </summary>
                  {[change.before, change.after].map(
                    (detail, i) =>
                      detail && (
                        <p key={i}>
                          <b>
                            {i ? 'Live' : 'Pinned'} ·{' '}
                            {detail.hit.score.toFixed(4)}
                          </b>{' '}
                          · {detail.document.length} tokens ·{' '}
                          {Object.entries(detail.contributions)
                            .map(
                              ([term, score]) =>
                                term +
                                ' × ' +
                                detail.document.frequencies[term] +
                                ' = ' +
                                score.toFixed(4),
                            )
                            .join(', ')}
                          <br />
                          {detail.hit.document.text}
                        </p>
                      ),
                  )}
                </details>
              ))}
            </>
          )}
        </div>
      )}
    </section>
  );
}

type HybridResult = {
  status: string;
  missingShards: number[];
  versions: Recording['versions'];
  page: {
    candidates: number;
    hits: (Hit & { bm25Rank: number; vectorRank: number; cosine: number })[];
  };
};

function HybridPanel({ query }: { query: string }) {
  const [result, setResult] = useState<HybridResult | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  async function compare() {
    setLoading(true);
    setResult(null);
    setError('');
    try {
      const report = await post<HybridResult>('/hybrid', {
        query,
        vector: [],
        vectorWeight: 0.5,
        depth: 100,
        offset: 0,
        limit: 10,
        timeoutMillis: 10000,
      });
      if (report.status === 'FAILED')
        setError('Could not match the same shard versions. Try again.');
      else setResult(report);
    } catch {
      setError('Hybrid search is unavailable. Try again.');
    } finally {
      setLoading(false);
    }
  }
  return (
    <div className="hybrid">
      <p>
        <b>Hybrid search</b> · Rank live documents by BM25 and spelling
        similarity with equal weight. Vector matches can include documents
        outside the Boolean query.
      </p>
      <button disabled={loading} onClick={() => void compare()}>
        {loading ? 'Comparing…' : 'Run live hybrid search'}
      </button>
      <div aria-live="polite">
        {error && <p>{error}</p>}
        {result && (
          <>
            <p>
              {result.status} · {result.page.candidates} candidates ·{' '}
              {Object.entries(result.versions)
                .map(([id, v]) => 'S' + id + ' / g' + v.generation)
                .join(' · ')}
              {result.missingShards.length > 0 &&
                ' · Missing shards ' + result.missingShards.join(', ')}
            </p>
            {result.page.hits.map((hit, i) => (
              <details key={hit.id}>
                <summary>
                  #{i + 1} · Doc {hit.id} · BM25 {hit.bm25Rank || '—'} · Vector{' '}
                  {hit.vectorRank || '—'}
                </summary>
                <p>
                  Fusion score {hit.score.toFixed(5)} · Cosine{' '}
                  {hit.vectorRank ? hit.cosine.toFixed(4) : '—'}
                </p>
                <p>{hit.document.text}</p>
              </details>
            ))}
          </>
        )}
      </div>
    </div>
  );
}
