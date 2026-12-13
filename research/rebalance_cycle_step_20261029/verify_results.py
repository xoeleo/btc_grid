from pathlib import Path
from decimal import Decimal as D
import json,csv,hashlib,gzip
import pandas as pd
R=Path(__file__).resolve().parent
snap=json.loads((R/'production_snapshot.json').read_text());raw=[x for x in snap['fills'] if x['side'] in ('BUY','SELL')];excluded=json.loads((R/'exclusions.json').read_text());assert len(excluded)==2;assert sorted((x['side'],x['qty']) for x in excluded)==[('BUY','0.1'),('SELL','0.028')]
with (R/'actual_clean_trades.csv').open() as f:clean=list(csv.DictReader(f))
ids={x['order_id'] for x in excluded};assert not any(x['client_order_id'] in ids for x in clean);assert len(raw)-len(clean)==2;assert len(clean)==4323;assert len({x['client_order_id'] for x in clean})==3839
from analyze import analyze_frame
actual=analyze_frame(clean,'actual_clean');assert actual['remaining_btc']==.451
for name in ['clean_baseline_olhc','clean_baseline_ohlc','clean_step1pct_olhc','clean_step1pct_ohlc','clean_step3permille_olhc','clean_step3permille_ohlc','accepted_step1pct_olhc']:
 f=pd.read_csv(R/name/'trades.csv');s=json.loads((R/name/'summary.json').read_text());assert f.timestamp_ms.min()==1791163761783;assert f.timestamp_ms.max()<=snap['cutoff_ms'];assert f.kind.isin(['grid','initial']).all();assert f.iloc[0]['price']==86961;assert f.iloc[0]['qty']==.03;assert f.iloc[0]['fee']==.9130905;assert s['manual_reduction_enabled']==False
 a=analyze_frame(f.to_dict('records'),name);assert abs(a['total_trading_fee']-s['trading_fees'])<1e-8;assert a['remaining_btc']==s['open_qty'];assert abs(a['marked_pnl_excluding_funding']-s['net_pnl']-s['funding_paid'])<1e-7
 if 'step1pct' in name:assert a['execution_count']==64 and abs(a['grid_only_paired_net_pnl_lifo']-133.634744432)<1e-6
 print('PASS',name,'native inventory + independent LIFO/cash identity + fees + initial execution + causal window')
for name,sha in json.loads((R/'data/manifest.json').read_text())['sha256'].items():assert hashlib.sha256((R/'data'/name).read_bytes()).hexdigest()==sha
b=pd.read_csv(R/'data/bars.csv.gz');assert (b.timestamp_ms.diff().dropna()==60000).all();assert b.timestamp_ms.iloc[-1]+60000<=snap['cutoff_ms'];print('PASS market data integrity, exclusions, actual ledger totals')
