from pathlib import Path
from concurrent.futures import ThreadPoolExecutor,as_completed
import pandas as pd,numpy as np,requests,json,time,hashlib
R=Path(__file__).resolve().parent
start=int(pd.Timestamp('2026-04-28',tz='UTC').timestamp()*1000);end=int(pd.Timestamp('2026-10-28',tz='UTC').timestamp()*1000)
b=pd.read_csv(R.parent/'reversible_grid_100_20261012/data/bybit_1m.csv.gz');b=b[b.timestamp_ms>=start]
lo=int(b.timestamp_ms.iloc[-1])+60000

def get(path,params):
 for i in range(4):
  try:
   r=requests.get('https://api.bybit.com'+path,params=params,timeout=25);r.raise_for_status();j=r.json();assert j['retCode']==0,j;return j['result']['list']
  except Exception:
   if i==3:raise
   time.sleep(1+i)
def chunk(job):
 label,a,z=job;path='/v5/market/kline' if label=='linear' else '/v5/market/mark-price-kline'
 rows=get(path,dict(category='linear',symbol='BTCUSDT',interval='1',start=a,end=z-1,limit=1000))
 f=pd.DataFrame([r[:5] for r in rows],columns=['timestamp_ms']+[label+'_'+x for x in ['open','high','low','close']]).apply(pd.to_numeric).sort_values('timestamp_ms')
 assert len(f)==(z-a)//60000
 return label,f
parts={'linear':[],'mark':[]};jobs=[(label,a,min(a+60000000,end)) for label in parts for a in range(lo,end,60000000)]
with ThreadPoolExecutor(max_workers=6) as pool:
 for i,f in enumerate(as_completed([pool.submit(chunk,j) for j in jobs]),1):
  label,d=f.result();parts[label].append(d)
  if i%20==0:print('price chunks',i,'/',len(jobs),flush=True)
x=pd.concat(parts['linear']).merge(pd.concat(parts['mark']),on='timestamp_ms',validate='one_to_one')
cols=['timestamp_ms']+[label+'_'+x for label in ['linear','mark'] for x in ['open','high','low','close']]
b=pd.concat([b[cols],x[cols]]).sort_values('timestamp_ms').reset_index(drop=True)
assert np.array_equal(b.timestamp_ms,np.arange(start,end,60000))
for prefix in ['linear_','mark_']:
 assert (b[prefix+'low']<=b[[prefix+'open',prefix+'close']].min(axis=1)).all()
 assert (b[prefix+'high']>=b[[prefix+'open',prefix+'close']].max(axis=1)).all()
f=pd.read_csv(R.parent/'reversible_grid_100_20261012/data/funding.csv');f=f[f.timestamp_ms>=start];last=int(f.timestamp_ms.max())
rows=[];cursor=end-1
while cursor>last:
 batch=get('/v5/market/funding/history',dict(category='linear',symbol='BTCUSDT',startTime=last+1,endTime=cursor,limit=200))
 if not batch:break
 rows+=batch;cursor=min(int(x['fundingRateTimestamp']) for x in batch)-1
extra=pd.DataFrame([{'timestamp_ms':int(r['fundingRateTimestamp']),'rate':float(r['fundingRate'])} for r in rows])
f=pd.concat([f,extra]).drop_duplicates('timestamp_ms').sort_values('timestamp_ms');f=f[(f.timestamp_ms>=start)&(f.timestamp_ms<end)]
assert np.array_equal(f.timestamp_ms,np.arange(start,end,28800000))
b['rate']=b.timestamp_ms.map(dict(zip(f.timestamp_ms,f.rate))).fillna(0)
b.to_csv(R/'bars.csv',index=False);f.to_csv(R/'funding.csv',index=False)
manifest=dict(start_utc='2026-04-28',end_exclusive_utc='2026-10-28',rows=len(b),funding_rows=len(f),source='Bybit public V5 BTCUSDT linear and mark candles, funding history; local archive plus fresh extension',downloaded_utc=pd.Timestamp.now(tz='UTC').isoformat(),sha256=hashlib.sha256((R/'bars.csv').read_bytes()).hexdigest(),start_price=float(b.linear_open.iloc[0]),end_price=float(b.linear_close.iloc[-1]),low=float(b.linear_low.min()),high=float(b.linear_high.max()))
(R/'manifest.json').write_text(json.dumps(manifest,indent=2));print(manifest,flush=True)
