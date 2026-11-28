import React from 'react';

export interface ChartPoint {
  label: string;
  value: number;
}

export const BarChartCard: React.FC<{
  title: string;
  data: ChartPoint[];
  accent?: string;
  valueFormatter?: (v: number) => string;
}> = ({ title, data, accent = '#1d4ed8', valueFormatter = (v) => v.toFixed(2) }) => {
  const maxVal = Math.max(1, ...data.map((d) => d.value));

  return (
    <div className="card">
      <h3 style={{ marginTop: 0, marginBottom: 14, fontSize: '1rem' }}>{title}</h3>
      {data.length === 0 ? (
        <div style={{ color: '#64748b', fontSize: '0.88rem', padding: '18px 0' }}>—</div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {data.map((pt, idx) => {
            const pct = Math.max(3, Math.round((pt.value / maxVal) * 100));
            return (
              <div key={`${pt.label}-${idx}`} style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '0.82rem' }}>
                  <span style={{ fontWeight: 600 }}>{pt.label}</span>
                  <span style={{ color: '#334155', fontWeight: 700 }}>{valueFormatter(pt.value)}</span>
                </div>
                <div style={{ background: '#e2e8f0', borderRadius: 999, height: 10, overflow: 'hidden' }}>
                  <div
                    style={{
                      width: `${pct}%`,
                      height: '100%',
                      background: accent,
                      borderRadius: 999,
                      transition: 'width 0.3s ease'
                    }}
                  />
                </div>
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
};
