"""Independent closed-pair accounting reference, without equity or funding accounting."""
import math
from pathlib import Path
import numpy as np,pandas as pd
R=Path(__file__).resolve().parent
bars=pd.read_csv(R/'bars.csv')

def reference(step,band=.3):
 p0=bars.linear_open.iloc[0];n=int(math.log1p(band)/math.log1p(step));levels=p0*(1+step)**np.arange(-n,n+1)
 unit=100000/sum(levels[1:]);held=np.zeros(2*n,dtype=bool);ready=np.full(2*n,-1);basis=np.zeros(2*n);profits=0.;fills=0;last=p0
 for i,(o,h,l,c) in enumerate(bars[['linear_open','linear_high','linear_low','linear_close']].itertuples(index=False,name=None)):
  for end in [o,l,h,c]:
   if end>last:
    lo=np.searchsorted(levels,last/1.0001,side='right');hi=np.searchsorted(levels,end/1.0001,side='right')
    for k in range(lo,hi):
     j=k-1
     if j<0 or j>=2*n or ready[j]>i:continue
     if (j<n and held[j]) or (j>=n and not held[j]):
      if held[j]:profits+=unit*(levels[k]-basis[j])-.00014*unit*(levels[k]+basis[j]);held[j]=False
      else:basis[j]=levels[k];held[j]=True
      ready[j]=i+1;fills+=1
   elif end<last:
    lo=np.searchsorted(levels,end/.9999);hi=np.searchsorted(levels,last/.9999)
    for j in range(hi-1,lo-1,-1):
     if j<0 or j>=2*n or ready[j]>i:continue
     if (j<n and not held[j]) or (j>=n and held[j]):
      if held[j]:profits+=unit*(basis[j]-levels[j])-.00014*unit*(levels[j]+basis[j]);held[j]=False
      else:basis[j]=levels[j];held[j]=True
      ready[j]=i+1;fills+=1
   last=end
 return profits,fills
if __name__=='__main__':
 f=pd.read_csv(R/'results.csv')
 for per in [1,3,5,26,28.25]:
  p,count=reference(per/1000);r=f[(f.band==.3)&(f.step_permille==per)&(f.path==0)].iloc[0]
  assert abs(p-r.closed_grid_pnl_usdt)<1e-6,(per,p,r.closed_grid_pnl_usdt)
  assert count==r.fill_count
  print('PASS independent reference',per,p,count,flush=True)
