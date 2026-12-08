import { TestBed } from '@angular/core/testing';

import { IndexingService } from './indexing.service';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

describe('IndexingService', () => {
  let service: IndexingService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(), 
        provideHttpClientTesting()
      ]
    });
    service = TestBed.inject(IndexingService);
    http = TestBed.inject(HttpTestingController);
  });

  it('should be created', () => {
    expect(service).toBeTruthy();
  });

  it('reads the latest commit SHA from the head endpoint', () => {
    let sha = '';
    service.latestCommit('octocat', 'Hello-World').subscribe(s => (sha = s));

    http.expectOne('/api/repos/octocat/Hello-World/head').flush({ commitSha: 'abc123'});

    expect(sha).toBe('abc123');
  })
});
