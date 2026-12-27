import { TestBed } from '@angular/core/testing';

import { AnswerStream } from './answer-stream';

describe('AnswerStream', () => {
  let service: AnswerStream;

  beforeEach(() => {
    TestBed.configureTestingModule({});
    service = TestBed.inject(AnswerStream);
  });

  it('should be created', () => {
    expect(service).toBeTruthy();
  });
});
